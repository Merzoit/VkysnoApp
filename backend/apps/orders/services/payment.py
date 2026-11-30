from __future__ import annotations

from datetime import datetime
from uuid import UUID

from django.db import IntegrityError, transaction
from django.utils import timezone
from django.utils.dateparse import parse_datetime

from apps.core.models import AuditLog
from apps.orders.exceptions import (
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
                    return self._reload(order.pk)

                if order.payment_status == PaymentStatus.PAID:
                    # Already paid under a different operation — no duplicate side effects.
                    return self._reload(order.pk)

                if order.cooking_status == "CANCELLED" and order.payment_status == PaymentStatus.UNPAID:
                    # Allow confirming payment on cancelled unpaid orders? Spec says cancel ≠ refund
                    # and payment is orthogonal. Confirming unpaid cancelled is odd but allowed
                    # unless we forbid it. Prefer forbidding only invalid transitions.
                    pass

                paid_at_value = paid_at or timezone.now()
                order.payment_status = PaymentStatus.PAID
                order.payment_method = payment_method
                order.payment_reference = payment_reference or ""
                order.paid_at = paid_at_value
                order.payment_confirmed_by = user
                order.payment_confirmation_source = PaymentConfirmationSource.OPERATOR_MANUAL
                order.payment_operation_id = operation_id
                order.save(
                    update_fields=[
                        "payment_status",
                        "payment_method",
                        "payment_reference",
                        "paid_at",
                        "payment_confirmed_by",
                        "payment_confirmation_source",
                        "payment_operation_id",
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
            existing = Order.objects.filter(payment_operation_id=operation_id).first()
            if existing is not None and existing.id == order_id:
                return self._reload(existing.pk)
            if existing is not None:
                raise OrderStateError(
                    "payment_operation_id already used for another order",
                    details={"operation_id": str(operation_id)},
                )
            raise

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
