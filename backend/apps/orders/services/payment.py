from __future__ import annotations

from datetime import datetime
from uuid import UUID

from django.db import IntegrityError, transaction
from django.utils import timezone
from django.utils.dateparse import parse_datetime

from apps.core.models import AuditLog
from apps.orders.exceptions import (
    IdempotencyConflictError,
    OrderNotFoundError,
    OrderStateError,
    ValidationDomainError,
)
from apps.orders.models import (
    Order,
    OrderEvent,
    OrderEventType,
    PaymentConfirmationSource,
    PaymentStatus,
)
from apps.orders.services.idempotency import hash_payment_request


class PaymentConfirmationService:
    def confirm(
        self,
        order_id: UUID,
        *,
        operation_id: UUID,
        payment_method: str,
        payment_reference: str,
        paid_at: datetime | None,
        user,
        device,
    ) -> Order:
        if not payment_method:
            raise ValidationDomainError("payment_method is required")

        request_hash = hash_payment_request(
            operation_id=operation_id,
            payment_method=payment_method,
            payment_reference=payment_reference or "",
            paid_at=paid_at,
        )

        try:
            with transaction.atomic():
                try:
                    order = (
                        Order.objects.select_for_update()
                        .prefetch_related("items", "events")
                        .get(pk=order_id)
                    )
                except Order.DoesNotExist as exc:
                    raise OrderNotFoundError() from exc

                if order.payment_operation_id == operation_id:
                    return self._resolve_idempotent(order, request_hash)

                if order.payment_status == PaymentStatus.PAID:
                    # Already paid under a different operation — no duplicate side effects,
                    # do not mutate stored payment audit fields.
                    return self._reload(order.pk)

                paid_at_value = paid_at or timezone.now()
                order.payment_status = PaymentStatus.PAID
                order.payment_method = payment_method
                order.payment_reference = payment_reference or ""
                order.paid_at = paid_at_value
                order.payment_confirmed_by = user
                order.payment_confirmation_source = PaymentConfirmationSource.OPERATOR_MANUAL
                order.payment_operation_id = operation_id
                order.payment_request_hash = request_hash
                order.save(
                    update_fields=[
                        "payment_status",
                        "payment_method",
                        "payment_reference",
                        "paid_at",
                        "payment_confirmed_by",
                        "payment_confirmation_source",
                        "payment_operation_id",
                        "payment_request_hash",
                        "updated_at",
                    ]
                )

                OrderEvent.objects.create(
                    order=order,
                    event_type=OrderEventType.PAYMENT_CONFIRMED,
                    payload={
                        "operation_id": str(operation_id),
                        "payment_method": payment_method,
                        "payment_reference": payment_reference or "",
                        "paid_at": paid_at_value.isoformat(),
                        "confirmation_source": PaymentConfirmationSource.OPERATOR_MANUAL,
                    },
                    actor_user=user,
                    actor_device=device,
                )
                AuditLog.objects.create(
                    action="PAYMENT_CONFIRMED",
                    entity_type="order",
                    entity_id=str(order.id),
                    actor_user=user,
                    device=device,
                    payload={
                        "operation_id": str(operation_id),
                        "payment_method": payment_method,
                        "payment_reference": payment_reference or "",
                        "paid_at": paid_at_value.isoformat(),
                        "order_number": order.number,
                        "total": order.total,
                    },
                )
                return self._reload(order.pk)
        except IntegrityError:
            # Unique payment_operation_id race: another worker confirmed with same op.
            with transaction.atomic():
                existing = (
                    Order.objects.select_for_update()
                    .filter(payment_operation_id=operation_id)
                    .first()
                )
                if existing is not None and existing.id == order_id:
                    return self._resolve_idempotent(existing, request_hash)
                if existing is not None:
                    raise OrderStateError(
                        "payment_operation_id already used for another order",
                        details={"operation_id": str(operation_id)},
                    )
                current = Order.objects.select_for_update().filter(pk=order_id).first()
                if current is not None and current.payment_status == PaymentStatus.PAID:
                    return self._reload(current.pk)
            raise

    def _resolve_idempotent(self, order: Order, request_hash: str) -> Order:
        # Legacy PAID rows may have payment_operation_id but empty payment_request_hash
        # (migration 0002 default ""). Those cannot be verified as identical replays.
        stored_hash = order.payment_request_hash or ""
        if not stored_hash or stored_hash != request_hash:
            raise IdempotencyConflictError(
                details={
                    "order_id": str(order.id),
                    "payment_operation_id": str(order.payment_operation_id),
                    "reason": "missing_or_mismatched_payment_request_hash",
                }
            )
        return self._reload(order.pk)

    def _reload(self, order_id: UUID) -> Order:
        return (
            Order.objects.select_related(
                "created_by_user",
                "created_by_device",
                "payment_confirmed_by",
            )
            .prefetch_related("items", "events")
            .get(pk=order_id)
        )


def parse_paid_at(value) -> datetime | None:
    if value in (None, ""):
        return None
    if isinstance(value, datetime):
        return value
    parsed = parse_datetime(str(value))
    if parsed is None:
        raise ValidationDomainError("Invalid paid_at", details={"paid_at": value})
    return parsed
