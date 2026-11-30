from __future__ import annotations

import logging
from urllib.parse import parse_qs

from channels.db import database_sync_to_async
from channels.middleware import BaseMiddleware
from django.utils import timezone

from apps.accounts.models import RoleCode
from apps.devices.models import Device, DeviceType

logger = logging.getLogger("apps.kitchen.realtime")

HEADER_DEVICE_ID = b"x-device-id"
HEADER_DEVICE_TOKEN = b"x-device-token"


class DeviceTokenWebsocketMiddleware(BaseMiddleware):
    """
    Authenticate kitchen WebSocket connections via handshake headers.

    Expects X-Device-Id and X-Device-Token (ASGI lowercases header names).
    Rejects query-string tokens. Does not log secrets.
    """

    async def __call__(self, scope, receive, send):
        if scope["type"] != "websocket":
            return await super().__call__(scope, receive, send)

        # Hard reject credentials in query string (insecure for tokens).
        query = parse_qs(scope.get("query_string", b"").decode("utf-8", errors="ignore"))
        if "device_token" in query or "token" in query or "device_id" in query:
            await self._reject(send, code=4401, reason="credentials_in_query_forbidden")
            return

        headers = {k.lower(): v for k, v in scope.get("headers", [])}
        device_id = headers.get(HEADER_DEVICE_ID, b"").decode("utf-8", errors="ignore").strip()
        device_token = headers.get(HEADER_DEVICE_TOKEN, b"").decode("utf-8", errors="ignore").strip()

        if not device_id or not device_token:
            await self._reject(send, code=4401, reason="device_auth_required")
            return

        device = await self._authenticate(device_id, device_token)
        if device is None:
            await self._reject(send, code=4401, reason="device_auth_failed")
            return

        scope["device"] = device
        scope["kitchen_station"] = device.kitchen_station
        return await super().__call__(scope, receive, send)

    @database_sync_to_async
    def _authenticate(self, device_id: str, device_token: str):
        try:
            device = Device.objects.select_related("role", "kitchen_station").get(id=device_id)
        except (Device.DoesNotExist, ValueError):
            return None
        if not device.verify_token(device_token):
            return None
        if device.device_type != DeviceType.KITCHEN:
            return None
        if device.kitchen_station_id is None:
            return None
        station = device.kitchen_station
        if station is None or not station.is_active:
            return None
        role = device.role
        if role is None or role.code != RoleCode.KITCHEN:
            return None
        Device.objects.filter(pk=device.pk).update(last_seen_at=timezone.now())
        return device

    async def _reject(self, send, *, code: int, reason: str):
        logger.info("websocket_auth_rejected reason=%s", reason)
        await send({"type": "websocket.close", "code": code})
