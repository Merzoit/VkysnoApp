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

    def schedule_tasks_created(self, order, tasks: Iterable) -> None:
        payload_by_station: dict[str, list[dict]] = defaultdict(list)
        order_id = str(order.id)
        order_number = order.number
        for task in tasks:
            station = getattr(task, "kitchen_station", None)
            station_id = getattr(station, "id", None) or getattr(task, "kitchen_station_id", None)
            if station_id is None:
                code = task.kitchen_station_snapshot_code
                from apps.kitchen.models import KitchenStation

                station_obj = KitchenStation.objects.filter(code=code, is_active=True).first()
                if station_obj is None:
                    logger.warning(
                        "skip_realtime_task missing_station task_id=%s code=%s",
                        task.id,
                        code,
                    )
                    continue
                station_id = station_obj.id
            elif station is not None and not station.is_active:
                continue

            item = task.order_item
            payload_by_station[str(station_id)].append(
                {
                    "id": str(task.id),
                    "task_id": str(task.id),
                    "order_item_id": str(item.id),
                    "product_name": item.product_name_snapshot,
                    "quantity": item.quantity,
                    "status": task.status,
                    "kitchen_station_code": task.kitchen_station_snapshot_code,
                }
            )

        messages = []
        for station_id, task_payloads in payload_by_station.items():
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
                            "items": task_payloads,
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

    def schedule_items_created(self, order, items: Iterable) -> None:
        """Compat: expand OrderItems to their KitchenTasks, then fan-out by station."""
        from apps.kitchen.models import KitchenTask

        item_list = list(items)
        if not item_list:
            return
        item_ids = [i.id for i in item_list]
        tasks = list(
            KitchenTask.objects.filter(order_item_id__in=item_ids).select_related(
                "order_item", "kitchen_station"
            )
        )
        if tasks:
            self.schedule_tasks_created(order, tasks)
            return
        # Pre-migration fallback: treat items as single-station tasks.
        self._schedule_legacy_items_created(order, item_list)

    def _schedule_legacy_items_created(self, order, items: list) -> None:
        payload_by_station: dict[str, list[dict]] = defaultdict(list)
        order_id = str(order.id)
        order_number = order.number
        for item in items:
            station = getattr(item, "kitchen_station", None)
            station_id = getattr(station, "id", None) or getattr(item, "kitchen_station_id", None)
            if station_id is None:
                code = item.kitchen_station_snapshot_code
                from apps.kitchen.models import KitchenStation

                station_obj = KitchenStation.objects.filter(code=code, is_active=True).first()
                if station_obj is None:
                    continue
                station_id = station_obj.id
            elif station is not None and not station.is_active:
                continue
            payload_by_station[str(station_id)].append(
                {
                    "id": str(item.id),
                    "order_item_id": str(item.id),
                    "product_name": item.product_name_snapshot,
                    "quantity": item.quantity,
                    "status": item.status,
                }
            )
        messages = [
            (
                station_group_name(station_id),
                {
                    "type": TYPE_ITEMS_CREATED,
                    "event_id": str(uuid.uuid4()),
                    "occurred_at": _iso_now(),
                    "data": {
                        "order_id": order_id,
                        "order_number": order_number,
                        "items": payloads,
                    },
                },
            )
            for station_id, payloads in payload_by_station.items()
        ]
        if not messages:
            return

        def _send():
            for group, message in messages:
                self._safe_group_send(group, message)

        transaction.on_commit(_send)

    def schedule_task_status_changed(self, *, order, task) -> None:
        from apps.kitchen.models import KitchenStation

        station = getattr(task, "kitchen_station", None)
        station_id = getattr(station, "id", None) or getattr(task, "kitchen_station_id", None)

        if station is not None:
            if not station.is_active:
                logger.warning(
                    "skip_status_event inactive_station task_id=%s station_id=%s",
                    task.id,
                    station.id,
                )
                return
            station_id = station.id
        elif station_id is not None:
            active = KitchenStation.objects.filter(id=station_id, is_active=True).exists()
            if not active:
                logger.warning(
                    "skip_status_event inactive_station task_id=%s station_id=%s",
                    task.id,
                    station_id,
                )
                return
        else:
            station_obj = KitchenStation.objects.filter(
                code=task.kitchen_station_snapshot_code, is_active=True
            ).first()
            if station_obj is None:
                logger.warning(
                    "skip_status_event missing_or_inactive_station task_id=%s code=%s",
                    task.id,
                    task.kitchen_station_snapshot_code,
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
                "item_id": str(task.order_item_id),
                "order_item_id": str(task.order_item_id),
                "task_id": str(task.id),
                "status": task.status,
                "kitchen_station_code": task.kitchen_station_snapshot_code,
            },
        }

        transaction.on_commit(lambda: self._safe_group_send(group, message))

    def schedule_item_status_changed(self, *, order, item) -> None:
        """Compat wrapper: publish for the task matching the item's primary station."""
        from apps.kitchen.models import KitchenTask

        task = (
            KitchenTask.objects.filter(order_item_id=item.id)
            .select_related("kitchen_station", "order_item")
            .order_by("created_at")
            .first()
        )
        if task is not None:
            self.schedule_task_status_changed(order=order, task=task)
            return
        # Extremely legacy path — should not run after migration.
        logger.warning("schedule_item_status_changed_without_task item_id=%s", item.id)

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
