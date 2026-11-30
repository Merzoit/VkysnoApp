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
from apps.kitchen.models import KitchenStatusIdempotencyReceipt
from apps.orders.models import (
    CookingStatus,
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


def recompute_cooking_status(item_statuses: list[str]) -> str:
    """
    Aggregate order cooking status from item statuses.

    - all NEW → NEW
    - any PREPARING → IN_PROGRESS
    - all terminal and at least one READY → READY
    - all CANCELLED → CANCELLED
    - mix of NEW and terminal without PREPARING → IN_PROGRESS (work started/partial)
    """
    if not item_statuses:
        return CookingStatus.NEW

    statuses = set(item_statuses)
    if statuses == {OrderItemStatus.NEW}:
        return CookingStatus.NEW
    if statuses == {OrderItemStatus.CANCELLED}:
        return CookingStatus.CANCELLED
    if OrderItemStatus.PREPARING in statuses:
        return CookingStatus.IN_PROGRESS

    terminal = {OrderItemStatus.READY, OrderItemStatus.CANCELLED}
    if statuses <= terminal and OrderItemStatus.READY in statuses:
        return CookingStatus.READY

    if OrderItemStatus.NEW in statuses and statuses - {OrderItemStatus.NEW}:
        return CookingStatus.IN_PROGRESS

    return CookingStatus.IN_PROGRESS


def _hash_status_request(*, operation_id, item_id, status: str) -> str:
    normalized = {
        "operation_id": str(operation_id),
        "item_id": str(item_id),
        "status": status,
    }
    raw = json.dumps(normalized, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


class KitchenStatusService:
    def list_items(self, *, device, status: str | None = None):
        station = self._require_station(device)
        qs = (
            OrderItem.objects.select_related("order")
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

    def get_item(self, item_id: UUID, *, device) -> OrderItem:
        station = self._require_station(device)
        item = (
            OrderItem.objects.select_related("order")
            .filter(pk=item_id, kitchen_station_snapshot_code=station.code)
            .first()
        )
        if item is None:
            raise KitchenItemNotFoundError()
        return item

    def update_status(
        self,
        item_id: UUID,
        *,
        status: str,
        operation_id: UUID,
        user,
        device,
    ) -> OrderItem:
        if status not in OrderItemStatus.values:
            raise KitchenValidationError("Unknown target status", details={"status": status})

        station = self._require_station(device)
        request_hash = _hash_status_request(
            operation_id=operation_id, item_id=item_id, status=status
        )

        existing = KitchenStatusIdempotencyReceipt.objects.filter(
            operation_id=operation_id
        ).first()
        if existing is not None:
            return self._resolve_receipt(existing, request_hash, station)

        try:
            with transaction.atomic():
                bare = (
                    OrderItem.objects.only("id", "order_id", "kitchen_station_snapshot_code")
                    .filter(pk=item_id)
                    .first()
                )
                if bare is None or bare.kitchen_station_snapshot_code != station.code:
                    raise KitchenItemNotFoundError()

                order = Order.objects.select_for_update().get(pk=bare.order_id)
                item = OrderItem.objects.select_for_update().select_related("order").get(pk=item_id)

                if item.kitchen_station_snapshot_code != station.code:
                    raise KitchenItemNotFoundError()

                # Re-check receipt under the transaction after locks (race window).
                existing = (
                    KitchenStatusIdempotencyReceipt.objects.select_for_update()
                    .filter(operation_id=operation_id)
                    .first()
                )
                if existing is not None:
                    return self._resolve_receipt(existing, request_hash, station)

                status_changed = False
                previous = item.status

                if item.status != status:
                    allowed = ALLOWED_TRANSITIONS.get(item.status, frozenset())
                    if status not in allowed:
                        raise KitchenStateError(
                            "Status transition is not allowed",
                            details={"from": item.status, "to": status},
                        )
                    item.status = status
                    item.save(update_fields=["status"])
                    status_changed = True

                    sibling_statuses = list(
                        OrderItem.objects.filter(order_id=order.id).values_list(
                            "status", flat=True
                        )
                    )
                    new_cooking = recompute_cooking_status(sibling_statuses)
                    if order.cooking_status != new_cooking:
                        order.cooking_status = new_cooking
                        order.save(update_fields=["cooking_status", "updated_at"])

                    OrderEvent.objects.create(
                        order=order,
                        event_type=OrderEventType.ITEM_STATUS_CHANGED,
                        operation_id=operation_id,
                        request_hash=request_hash,
                        payload={
                            "item_id": str(item.id),
                            "from_status": previous,
                            "to_status": status,
                            "station": station.code,
                            "order_cooking_status": order.cooking_status,
                        },
                        actor_user=user,
                        actor_device=device,
                    )
                    from apps.kitchen.realtime.publisher import KitchenRealtimePublisher

                    KitchenRealtimePublisher().schedule_item_status_changed(
                        order=order, item=item
                    )

                KitchenStatusIdempotencyReceipt.objects.create(
                    operation_id=operation_id,
                    request_hash=request_hash,
                    order_item=item,
                    target_status=status,
                    status_changed=status_changed,
                    actor_user=user,
                    actor_device=device,
                )
                return self._reload_item(item.pk)
        except IntegrityError:
            existing = KitchenStatusIdempotencyReceipt.objects.filter(
                operation_id=operation_id
            ).first()
            if existing is None:
                raise
            return self._resolve_receipt(existing, request_hash, station)

    def _resolve_receipt(
        self,
        receipt: KitchenStatusIdempotencyReceipt,
        request_hash: str,
        station,
    ) -> OrderItem:
        stored = receipt.request_hash or ""
        if not stored or stored != request_hash:
            raise KitchenIdempotencyConflictError(
                details={
                    "operation_id": str(receipt.operation_id),
                    "reason": "missing_or_mismatched_request_hash",
                }
            )
        item = (
            OrderItem.objects.select_related("order")
            .filter(
                pk=receipt.order_item_id,
                kitchen_station_snapshot_code=station.code,
            )
            .first()
        )
        if item is None:
            raise KitchenItemNotFoundError()
        return item

    def _reload_item(self, item_id: UUID) -> OrderItem:
        return OrderItem.objects.select_related("order").get(pk=item_id)

    def _require_station(self, device):
        station = getattr(device, "kitchen_station", None)
        if station is None:
            raise KitchenValidationError(
                "Kitchen device has no assigned station",
                details={},
            )
        return station
