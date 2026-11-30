from __future__ import annotations

import hashlib
import json
from uuid import UUID

from django.db import IntegrityError, transaction

from apps.kitchen.exceptions import (
    KitchenIdempotencyConflictError,
    KitchenItemNotFoundError,
    KitchenStateError,
    KitchenValidationError,
)
from apps.kitchen.models import KitchenStatusIdempotencyReceipt, KitchenTask
from apps.kitchen.services.aggregation import aggregate_item_status, recompute_cooking_status
from apps.orders.models import (
    Order,
    OrderEvent,
    OrderEventType,
    OrderItem,
    OrderItemStatus,
)

ALLOWED_TRANSITIONS: dict[str, frozenset[str]] = {
    OrderItemStatus.NEW: frozenset({OrderItemStatus.PREPARING, OrderItemStatus.CANCELLED}),
    OrderItemStatus.PREPARING: frozenset({OrderItemStatus.READY, OrderItemStatus.CANCELLED}),
    OrderItemStatus.READY: frozenset(),
    OrderItemStatus.CANCELLED: frozenset(),
}

ACTIVE_LIST_STATUSES = (OrderItemStatus.NEW, OrderItemStatus.PREPARING)


def _hash_status_request(*, operation_id, task_id, status: str) -> str:
    normalized = {
        "operation_id": str(operation_id),
        "task_id": str(task_id),
        "status": status,
    }
    raw = json.dumps(normalized, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


class KitchenStatusService:
    def list_tasks(self, *, device, status: str | None = None):
        station = self._require_station(device)
        qs = (
            KitchenTask.objects.select_related("order_item", "order_item__order", "kitchen_station")
            .filter(kitchen_station_snapshot_code=station.code)
            .order_by("created_at", "id")
        )
        if status:
            if status not in OrderItemStatus.values:
                raise KitchenValidationError(
                    "Unknown status filter",
                    details={"status": status},
                )
            qs = qs.filter(status=status)
        else:
            qs = qs.filter(status__in=ACTIVE_LIST_STATUSES)
        return station, qs

    # Compat aliases used by older call sites / tests during transition.
    def list_items(self, *, device, status: str | None = None):
        return self.list_tasks(device=device, status=status)

    def get_task(self, task_or_item_id: UUID, *, device) -> KitchenTask:
        station = self._require_station(device)
        task = self._resolve_task_for_station(task_or_item_id, station)
        if task is None:
            raise KitchenItemNotFoundError()
        return task

    def get_item(self, item_id: UUID, *, device) -> KitchenTask:
        """Backward-compatible name: returns the station-scoped KitchenTask."""
        return self.get_task(item_id, device=device)

    def update_status(
        self,
        task_or_item_id: UUID,
        *,
        status: str,
        operation_id: UUID,
        user,
        device,
    ) -> KitchenTask:
        if status not in OrderItemStatus.values:
            raise KitchenValidationError("Unknown target status", details={"status": status})

        station = self._require_station(device)
        task_hint = self._resolve_task_for_station(task_or_item_id, station)

        existing = KitchenStatusIdempotencyReceipt.objects.filter(
            operation_id=operation_id
        ).select_related("kitchen_task", "order_item").first()
        if existing is not None:
            self._assert_receipt_hash(
                existing,
                operation_id=operation_id,
                status=status,
                task_hint=task_hint,
                url_id=task_or_item_id,
            )
            return self._task_from_receipt(existing, station)

        if task_hint is None:
            raise KitchenItemNotFoundError()

        try:
            with transaction.atomic():
                task = self._resolve_task_for_station(task_or_item_id, station, for_update=True)
                if task is None:
                    raise KitchenItemNotFoundError()

                request_hash = _hash_status_request(
                    operation_id=operation_id, task_id=task.id, status=status
                )

                # Re-check receipt under the transaction after locks (race window).
                existing = (
                    KitchenStatusIdempotencyReceipt.objects.select_for_update()
                    .filter(operation_id=operation_id)
                    .first()
                )
                if existing is not None:
                    self._assert_receipt_hash(
                        existing,
                        operation_id=operation_id,
                        status=status,
                        task_hint=task,
                        url_id=task_or_item_id,
                    )
                    return self._task_from_receipt(existing, station)

                order = Order.objects.select_for_update().get(pk=task.order_item.order_id)
                item = OrderItem.objects.select_for_update().get(pk=task.order_item_id)
                # Do not select_related nullable kitchen_station under FOR UPDATE (Postgres).
                task = (
                    KitchenTask.objects.select_for_update()
                    .select_related("order_item", "order_item__order")
                    .get(pk=task.pk)
                )

                if task.kitchen_station_snapshot_code != station.code:
                    raise KitchenItemNotFoundError()

                status_changed = False
                previous = task.status

                if task.status != status:
                    allowed = ALLOWED_TRANSITIONS.get(task.status, frozenset())
                    if status not in allowed:
                        raise KitchenStateError(
                            "Status transition is not allowed",
                            details={"from": task.status, "to": status},
                        )
                    task.status = status
                    task.save(update_fields=["status", "updated_at"])
                    status_changed = True

                    sibling_task_statuses = list(
                        KitchenTask.objects.filter(order_item_id=item.id).values_list(
                            "status", flat=True
                        )
                    )
                    new_item_status = aggregate_item_status(sibling_task_statuses)
                    if item.status != new_item_status:
                        item.status = new_item_status
                        item.save(update_fields=["status"])

                    sibling_item_statuses = list(
                        OrderItem.objects.filter(order_id=order.id).values_list(
                            "status", flat=True
                        )
                    )
                    new_cooking = recompute_cooking_status(sibling_item_statuses)
                    if order.cooking_status != new_cooking:
                        order.cooking_status = new_cooking
                        order.save(update_fields=["cooking_status", "updated_at"])

                    OrderEvent.objects.create(
                        order=order,
                        event_type=OrderEventType.ITEM_STATUS_CHANGED,
                        operation_id=operation_id,
                        request_hash=request_hash,
                        payload={
                            "task_id": str(task.id),
                            "item_id": str(item.id),
                            "order_item_id": str(item.id),
                            "from_status": previous,
                            "to_status": status,
                            "station": station.code,
                            "item_status": item.status,
                            "order_cooking_status": order.cooking_status,
                        },
                        actor_user=user,
                        actor_device=device,
                    )
                    from apps.kitchen.realtime.publisher import KitchenRealtimePublisher

                    KitchenRealtimePublisher().schedule_task_status_changed(
                        order=order, task=task
                    )

                KitchenStatusIdempotencyReceipt.objects.create(
                    operation_id=operation_id,
                    request_hash=request_hash,
                    order_item_id=task.order_item_id,
                    kitchen_task=task,
                    target_status=status,
                    status_changed=status_changed,
                    actor_user=user,
                    actor_device=device,
                )
                return self._reload_task(task.pk)
        except IntegrityError:
            existing = KitchenStatusIdempotencyReceipt.objects.filter(
                operation_id=operation_id
            ).first()
            if existing is None:
                raise
            self._assert_receipt_hash(
                existing,
                operation_id=operation_id,
                status=status,
                task_hint=task_hint,
                url_id=task_or_item_id,
            )
            return self._task_from_receipt(existing, station)

    def _legacy_item_hash(self, *, operation_id, item_id, status: str) -> str:
        raw = json.dumps(
            {
                "operation_id": str(operation_id),
                "item_id": str(item_id),
                "status": status,
            },
            ensure_ascii=False,
            separators=(",", ":"),
            sort_keys=True,
        )
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()

    def _assert_receipt_hash(
        self,
        receipt: KitchenStatusIdempotencyReceipt,
        *,
        operation_id: UUID,
        status: str,
        task_hint: KitchenTask | None,
        url_id: UUID,
    ) -> None:
        """
        Compare receipt hash to hashes derived from *this request's target*.

        Do not include receipt.kitchen_task_id in candidates — that would make any
        same-status replay succeed even when aimed at a different station/item.
        """
        stored = receipt.request_hash or ""
        candidates: set[str] = {
            self._legacy_item_hash(operation_id=operation_id, item_id=url_id, status=status),
        }
        if task_hint is not None:
            candidates.add(
                _hash_status_request(
                    operation_id=operation_id, task_id=task_hint.id, status=status
                )
            )
            candidates.add(
                self._legacy_item_hash(
                    operation_id=operation_id,
                    item_id=task_hint.order_item_id,
                    status=status,
                )
            )
        if not stored or stored not in candidates:
            raise KitchenIdempotencyConflictError(
                details={
                    "operation_id": str(receipt.operation_id),
                    "reason": "missing_or_mismatched_request_hash",
                }
            )

    def _task_from_receipt(
        self, receipt: KitchenStatusIdempotencyReceipt, station
    ) -> KitchenTask:
        task = None
        if receipt.kitchen_task_id:
            task = (
                KitchenTask.objects.select_related("order_item", "order_item__order")
                .filter(
                    pk=receipt.kitchen_task_id,
                    kitchen_station_snapshot_code=station.code,
                )
                .first()
            )
        if task is None:
            task = (
                KitchenTask.objects.select_related("order_item", "order_item__order")
                .filter(
                    order_item_id=receipt.order_item_id,
                    kitchen_station_snapshot_code=station.code,
                )
                .first()
            )
        if task is None:
            raise KitchenItemNotFoundError()
        return task

    def _resolve_task_for_station(self, task_or_item_id: UUID, station, *, for_update: bool = False):
        """
        Resolve KitchenTask by task UUID, or by OrderItem UUID scoped to device station.

        Multi-station: HOT device + order_item_id updates only the HOT task (never COLD).
        """
        # Avoid select_related(nullable kitchen_station) with FOR UPDATE on Postgres.
        qs = KitchenTask.objects.select_related("order_item", "order_item__order")
        if for_update:
            qs = qs.select_for_update()

        by_task = qs.filter(
            pk=task_or_item_id,
            kitchen_station_snapshot_code=station.code,
        ).first()
        if by_task is not None:
            return by_task

        return qs.filter(
            order_item_id=task_or_item_id,
            kitchen_station_snapshot_code=station.code,
        ).first()

    def _reload_task(self, task_id: UUID) -> KitchenTask:
        return KitchenTask.objects.select_related(
            "order_item", "order_item__order", "kitchen_station"
        ).get(pk=task_id)

    def _require_station(self, device):
        station = getattr(device, "kitchen_station", None)
        if station is None:
            raise KitchenValidationError(
                "Kitchen device has no assigned station",
                details={},
            )
        return station


# Re-export for existing imports (tests, __init__).
__all__ = [
    "ALLOWED_TRANSITIONS",
    "ACTIVE_LIST_STATUSES",
    "KitchenStatusService",
    "aggregate_item_status",
    "recompute_cooking_status",
]
