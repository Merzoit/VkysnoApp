from __future__ import annotations

import json
import logging
import time

from channels.generic.websocket import AsyncJsonWebsocketConsumer

from apps.kitchen.realtime.events import (
    INCOMING_RATE_LIMIT_CLOSE_AFTER,
    INCOMING_RATE_LIMIT_COUNT,
    INCOMING_RATE_WINDOW_SECONDS,
    MAX_INCOMING_BYTES,
    TYPE_CONNECTION_READY,
    TYPE_ERROR,
    TYPE_PING,
    TYPE_PONG,
    station_group_name,
)

logger = logging.getLogger("apps.kitchen.realtime")


class KitchenStationConsumer(AsyncJsonWebsocketConsumer):
    """Kitchen tablet WebSocket: station-scoped notifications only."""

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.group_name: str | None = None
        self._incoming_timestamps: list[float] = []
        self._consecutive_rate_limits: int = 0

    async def connect(self):
        device = self.scope.get("device")
        station = self.scope.get("kitchen_station")
        if device is None or station is None:
            await self.close(code=4401)
            return

        self.group_name = station_group_name(station.id)
        await self.channel_layer.group_add(self.group_name, self.channel_name)
        await self.accept()
        await self.send_json(
            {
                "type": TYPE_CONNECTION_READY,
                "data": {
                    "device_id": str(device.id),
                    "station_id": str(station.id),
                },
            }
        )

    async def disconnect(self, code):
        if self.group_name:
            try:
                await self.channel_layer.group_discard(self.group_name, self.channel_name)
            except Exception:
                logger.exception("group_discard_failed")

    async def receive(self, text_data=None, bytes_data=None, **kwargs):
        if not await self._allow_incoming():
            return
        if bytes_data is not None:
            await self._send_error("binary_not_supported")
            return
        if text_data is None:
            return
        if len(text_data.encode("utf-8")) > MAX_INCOMING_BYTES:
            await self._send_error("message_too_large")
            return
        try:
            content = json.loads(text_data)
        except json.JSONDecodeError:
            await self._send_error("invalid_json")
            return
        if not isinstance(content, dict):
            await self._send_error("invalid_payload")
            return
        await self.receive_json(content)

    async def receive_json(self, content, **kwargs):
        msg_type = content.get("type")
        if msg_type == TYPE_PING:
            await self.send_json({"type": TYPE_PONG})
            return
        await self._send_error("unknown_message_type")

    async def kitchen_event(self, event):
        message = event.get("message")
        if isinstance(message, dict):
            await self.send_json(message)

    async def _allow_incoming(self) -> bool:
        """Per-connection sliding window rate limit for all inbound frames."""
        now = time.monotonic()
        window_start = now - INCOMING_RATE_WINDOW_SECONDS
        self._incoming_timestamps = [t for t in self._incoming_timestamps if t >= window_start]
        if len(self._incoming_timestamps) >= INCOMING_RATE_LIMIT_COUNT:
            self._consecutive_rate_limits += 1
            if self._consecutive_rate_limits >= INCOMING_RATE_LIMIT_CLOSE_AFTER:
                logger.info("websocket_rate_limit_close")
                await self.close(code=4429)
                return False
            await self._send_error("rate_limited")
            return False
        self._incoming_timestamps.append(now)
        self._consecutive_rate_limits = 0
        return True

    async def _send_error(self, code: str):
        await self.send_json({"type": TYPE_ERROR, "data": {"code": code}})
