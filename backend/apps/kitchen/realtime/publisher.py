from __future__ import annotations

import logging
import uuid
from collections import defaultdict
from typing import Iterable

from asgiref.sync import async_to_sync
from channels.layers import get_channel_layer
from django.db import transaction
from django.utils import timezone

from apps.kitchen.realtime.events import (
    TYPE_ITEMS_CREATED,
    TYPE_ITEM_STATUS_CHANGED,
    station_group_name,
)

logger = logging.getLogger("apps.kitchen.realtime")


def _iso_now() -> str:
    return timezone.now().isoformat()


class KitchenRealtimePublisher:
    """
    Best-effort kitchen WebSocket publisher.

    Call schedule_* methods from inside a DB transaction; they register
    transaction.on_commit hooks so messages are never sent before commit.
    Channel/Redis failures are logged and do not raise to callers.
    """

    def schedule_items_created(self, order, items: Iterable) -> None:
        payload_by_station: dict[str, list[dict]] = defaultdict(list)
        order_id = str(order.id)
        order_number = order.number
        for item in items:
            station = getattr(item, "kitchen_station", None)
            station_id = getattr(station, "id", None) or getattr(item, "kitchen_station_id", None)
            if station_id is None:
                # Resolve by snapshot code when FK is null
                code = item.kitchen_station_snapshot_code
                from apps.kitchen.models import KitchenStation

                station_obj = KitchenStation.objects.filter(code=code, is_active=True).first()
                if station_obj is None:
                    logger.warning(
                        "skip_realtime_item missing_station item_id=%s code=%s",
                        item.id,
                        code,
                    )
                    continue
                station_id = station_obj.id
            elif station is not None and not station.is_active:
                continue

            payload_by_station[str(station_id)].append(
                {
                    "id": str(item.id),
                    "product_name": item.product_name_snapshot,
                    "quantity": item.quantity,
                    "status": item.status,
                }
            )

        messages = []
        for station_id, item_payloads in payload_by_station.items():
            messages.append(
                (
                    station_group_name(station_id),
                    {
                        "type": TYPE_ITEMS_CREATED,
                        "event_id": str(uuid.uuid4()),
                        "occurred_at": _iso_now(),
                        "data": {
                            "order_id": order_id,
                            "order_number": order_number,
                            "items": item_payloads,
                        },
                    },
                )
            )

        if not messages:
            return

        def _send():
            for group, message in messages:
                self._safe_group_send(group, message)

        transaction.on_commit(_send)

    def schedule_item_status_changed(self, *, order, item) -> None:
        from apps.kitchen.models import KitchenStation

        station = getattr(item, "kitchen_station", None)
        station_id = getattr(station, "id", None) or getattr(item, "kitchen_station_id", None)

        if station is not None:
            if not station.is_active:
                logger.warning(
                    "skip_status_event inactive_station item_id=%s station_id=%s",
                    item.id,
                    station.id,
                )
                return
            station_id = station.id
        elif station_id is not None:
            active = KitchenStation.objects.filter(id=station_id, is_active=True).exists()
            if not active:
                logger.warning(
                    "skip_status_event inactive_station item_id=%s station_id=%s",
                    item.id,
                    station_id,
                )
                return
        else:
            station_obj = KitchenStation.objects.filter(
                code=item.kitchen_station_snapshot_code, is_active=True
            ).first()
            if station_obj is None:
                logger.warning(
                    "skip_status_event missing_or_inactive_station item_id=%s code=%s",
                    item.id,
                    item.kitchen_station_snapshot_code,
                )
                return
            station_id = station_obj.id

        group = station_group_name(station_id)
        message = {
            "type": TYPE_ITEM_STATUS_CHANGED,
            "event_id": str(uuid.uuid4()),
            "occurred_at": _iso_now(),
            "data": {
                "order_id": str(order.id),
                "item_id": str(item.id),
                "status": item.status,
            },
        }

        transaction.on_commit(lambda: self._safe_group_send(group, message))

    def _safe_group_send(self, group: str, message: dict) -> None:
        """Best-effort publish; never raise into on_commit callers."""
        try:
            channel_layer = get_channel_layer()
            if channel_layer is None:
                logger.error(
                    "channel_layer_unavailable group=%s type=%s",
                    group,
                    message.get("type"),
                )
                return
            async_to_sync(channel_layer.group_send)(
                group,
                {"type": "kitchen.event", "message": message},
            )
        except Exception:
            logger.exception(
                "realtime_publish_failed group=%s type=%s",
                group,
                message.get("type"),
            )
