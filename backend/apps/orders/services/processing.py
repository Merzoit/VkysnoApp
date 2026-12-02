from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from django.db import IntegrityError, transaction
from django.utils.dateparse import parse_datetime

from apps.customers.errors import CustomerError
from apps.customers.identity import audit_order_link, get_locked_customer, local_identity, require_active
from apps.customers.models import RequestStatus
from apps.kitchen.models import KitchenTask
from apps.menu.models import MenuCategory, Product
from apps.orders.exceptions import (
    BonusRedeemRequiredError,
    IdempotencyConflictError,
    MenuVersionStaleError,
    OrderNotFoundError,
    PriceConflictError,
    ValidationDomainError,
)
from apps.orders.models import (
    CookingStatus,
    Order,
    OrderEvent,
    OrderEventType,
    OrderItem,
    OrderItemStatus,
    OrderSource,
    PaymentStatus,
)
from apps.orders.services.idempotency import hash_create_request
from apps.orders.services.numbering import next_order_number
from apps.orders.services.pricing import PricingService


@dataclass(frozen=True)
class ClientItemSnapshot:
    product_name: str
    unit_price: int
    discount: int
    kitchen_station_code: str
    menu_version: int


@dataclass(frozen=True)
class CreateOrderItemCommand:
    id: UUID
    product_id: UUID
    quantity: int
    comment: str
    client_snapshot: ClientItemSnapshot


@dataclass(frozen=True)
class CreateOrderCommand:
    operation_id: UUID
    order_id: UUID
    comment: str
    client_created_at: datetime | None
    menu_version: int
    bonus_to_spend: int
    promotion_ids: tuple[str, ...]
    items: tuple[CreateOrderItemCommand, ...]
    raw_payload: dict


class OrderProcessingService:
    def __init__(self, pricing: PricingService | None = None):
        self.pricing = pricing or PricingService()

    def create(self, command: CreateOrderCommand, *, user, device) -> Order:
        request_hash = hash_create_request(command.raw_payload)
        existing = self._find_existing(command.order_id, command.operation_id)
        if existing is not None:
            return self._resolve_idempotent(existing, request_hash)

        if command.bonus_to_spend > 0:
            raise BonusRedeemRequiredError()
        if command.promotion_ids:
            raise ValidationDomainError(
                "Promotions are not supported in this stage",
                details={"promotion_ids": list(command.promotion_ids)},
            )
        if not command.items:
            raise ValidationDomainError("Order must contain at least one item")

        item_ids = [item.id for item in command.items]
        if len(item_ids) != len(set(item_ids)):
            raise ValidationDomainError("Duplicate item ids in request")

        try:
            with transaction.atomic():
                customer, match = self._resolve_customer(command.raw_payload, device)
                products = self._load_products(command.items)
                self._validate_snapshots(command, products)
                priced = self.pricing.calculate(
                    [(products[item.product_id], item.quantity) for item in command.items]
                )
                order = Order(
                    id=command.order_id,
                    number=next_order_number(),
                    source=OrderSource.INTERNAL_OPERATOR,
                    create_operation_id=command.operation_id,
                    create_request_hash=request_hash,
                    client_created_at=command.client_created_at,
                    customer=customer,
                    customer_match=match,
                    created_by_device=device,
                    created_by_user=user,
                    payment_status=PaymentStatus.UNPAID,
                    cooking_status=CookingStatus.NEW,
                    subtotal=priced.subtotal,
                    discount_total=priced.discount_total,
                    bonus_spent=priced.bonus_spent,
                    total=priced.total,
                    comment=command.comment,
                    menu_version_snapshot=command.menu_version,
                    pricing_snapshot=priced.pricing_snapshot,
                )
                order.save()
                if customer is not None:
                    audit_order_link(order, actor=user, device=device)

                created_tasks: list[KitchenTask] = []
                for item, line in zip(command.items, priced.lines, strict=True):
                    product = products[item.product_id]
                    stations = product.ordered_kitchen_stations()
                    if not stations:
                        raise ValidationDomainError(
                            "Product has no kitchen stations",
                            details={"product_id": str(product.id)},
                        )
                    primary = stations[0]
                    order_item = OrderItem.objects.create(
                        id=item.id,
                        order=order,
                        product=product,
                        product_name_snapshot=product.name,
                        unit_price_snapshot=line.unit_price,
                        discount_snapshot=line.discount,
                        # Legacy single-station fields: primary station for Android/compat.
                        kitchen_station_snapshot_code=primary.code,
                        kitchen_station=primary,
                        menu_version_snapshot=product.version,
                        quantity=item.quantity,
                        status=OrderItemStatus.NEW,
                        comment=item.comment,
                    )
                    for station in stations:
                        created_tasks.append(
                            KitchenTask.objects.create(
                                order_item=order_item,
                                kitchen_station=station,
                                kitchen_station_snapshot_code=station.code,
                                status=OrderItemStatus.NEW,
                            )
                        )

                OrderEvent.objects.create(
                    order=order,
                    event_type=OrderEventType.ORDER_CREATED,
                    payload={
                        "source": OrderSource.INTERNAL_OPERATOR,
                        "total": order.total,
                        "item_count": len(command.items),
                        "kitchen_task_count": len(created_tasks),
                    },
                    actor_user=user,
                    actor_device=device,
                )
                created = (
                    Order.objects.select_related(
                        "created_by_user",
                        "created_by_device",
                        "payment_confirmed_by",
                    )
                    .prefetch_related(
                        "items__kitchen_station",
                        "items__kitchen_tasks__kitchen_station",
                        "events",
                    )
                    .get(pk=order.pk)
                )
                from apps.kitchen.realtime.publisher import KitchenRealtimePublisher

                KitchenRealtimePublisher().schedule_tasks_created(created, created_tasks)
                return created
        except IntegrityError:
            existing = self._find_existing(command.order_id, command.operation_id)
            if existing is None:
                raise
            return self._resolve_idempotent(existing, request_hash)

    def _resolve_customer(self, payload, device):
        customer_id = payload.get("customer_id")
        match = None
        local_id = payload.get("customer_local_id")
        if local_id is not None:
            customer_id, match = local_identity(local_id, device)
            if match is not None and match.status == RequestStatus.PENDING:
                # The sale is retained while its offline customer identity awaits proof.
                return None, match
            if not customer_id or (match is not None and match.status != RequestStatus.RESOLVED):
                raise ValidationDomainError("Offline customer is not synchronized")
        if customer_id is None:
            return None, None
        try:
            customer = get_locked_customer(customer_id)
            require_active(customer)
        except CustomerError:
            raise ValidationDomainError("Customer is not available for orders") from None
        return customer, match

    def cancel(self, order_id: UUID, *, user, device) -> Order:
        with transaction.atomic():
            try:
                order = (
                    Order.objects.select_for_update()
                    .prefetch_related("items", "events")
                    .get(pk=order_id)
                )
            except Order.DoesNotExist as exc:
                raise OrderNotFoundError() from exc

            if order.cooking_status == CookingStatus.CANCELLED:
                return order

            order.cooking_status = CookingStatus.CANCELLED
            # payment_status intentionally unchanged (cancel ≠ refund)
            order.save(update_fields=["cooking_status", "updated_at"])
            order.items.exclude(status=OrderItemStatus.CANCELLED).update(
                status=OrderItemStatus.CANCELLED
            )
            KitchenTask.objects.filter(order_item__order_id=order.id).exclude(
                status=OrderItemStatus.CANCELLED
            ).update(status=OrderItemStatus.CANCELLED)
            OrderEvent.objects.create(
                order=order,
                event_type=OrderEventType.ORDER_CANCELLED,
                payload={
                    "payment_status": order.payment_status,
                    "note": "Cancellation does not imply refund",
                },
                actor_user=user,
                actor_device=device,
            )
            return (
                Order.objects.select_related(
                    "created_by_user",
                    "created_by_device",
                    "payment_confirmed_by",
                )
                .prefetch_related("items", "events")
                .get(pk=order.pk)
            )

    def get(self, order_id: UUID) -> Order:
        try:
            return (
                Order.objects.select_related(
                    "created_by_user",
                    "created_by_device",
                    "payment_confirmed_by",
                )
                .prefetch_related("items", "events")
                .get(pk=order_id)
            )
        except Order.DoesNotExist as exc:
            raise OrderNotFoundError() from exc

    def list_orders(self):
        return (
            Order.objects.select_related(
                "created_by_user",
                "created_by_device",
                "payment_confirmed_by",
            )
            .prefetch_related("items", "events")
            .order_by("-created_at")
        )

    def _find_existing(self, order_id: UUID, operation_id: UUID) -> Order | None:
        order = (
            Order.objects.filter(pk=order_id)
            .select_related("created_by_user", "created_by_device", "payment_confirmed_by")
            .prefetch_related("items", "events")
            .first()
        )
        if order is not None:
            return order
        return (
            Order.objects.filter(create_operation_id=operation_id)
            .select_related("created_by_user", "created_by_device", "payment_confirmed_by")
            .prefetch_related("items", "events")
            .first()
        )

    def _resolve_idempotent(self, order: Order, request_hash: str) -> Order:
        if order.create_request_hash != request_hash:
            raise IdempotencyConflictError(
                details={
                    "order_id": str(order.id),
                    "create_operation_id": str(order.create_operation_id),
                }
            )
        return order

    def _load_products(self, items: tuple[CreateOrderItemCommand, ...]) -> dict[UUID, Product]:
        """
        Load catalog rows used for validation/pricing under row locks.

        Strategy: lock Product rows (and their categories) in ascending UUID order
        inside the create transaction so concurrent menu edits cannot change price,
        name, station, version, or availability between validation and snapshot
        persist. Gaps in lock order are avoided by sorting IDs before select_for_update.
        """
        product_ids = sorted({item.product_id for item in items}, key=str)
        qs = (
            Product.objects.select_related("kitchen_station", "category")
            .prefetch_related("kitchen_stations")
            .select_for_update()
            .filter(id__in=product_ids)
            .order_by("id")
        )
        products = {p.id: p for p in qs}
        missing = [str(pid) for pid in product_ids if pid not in products]
        if missing:
            raise ValidationDomainError(
                "One or more products do not exist",
                details={"product_ids": missing},
            )

        category_ids = sorted({p.category_id for p in products.values()}, key=str)
        # Re-lock categories in stable order so is_active cannot flip mid-create.
        locked_categories = {
            c.id: c
            for c in MenuCategory.objects.select_for_update()
            .filter(id__in=category_ids)
            .order_by("id")
        }
        for product in products.values():
            category = locked_categories.get(product.category_id) or product.category
            if not product.is_active or not product.is_available or not category.is_active:
                raise ValidationDomainError(
                    "Product is not available for ordering",
                    details={"product_id": str(product.id)},
                )
            if not product.ordered_kitchen_stations():
                raise ValidationDomainError(
                    "Product has no kitchen stations",
                    details={"product_id": str(product.id)},
                )
        return products

    def _validate_snapshots(
        self,
        command: CreateOrderCommand,
        products: dict[UUID, Product],
    ) -> None:
        # Catalog epoch for the order = max Product.version among locked items.
        # Client must match exactly: older and newer client versions are rejected.
        catalog_version = max(int(p.version) for p in products.values())
        if command.menu_version != catalog_version:
            raise MenuVersionStaleError(
                details={
                    "order_menu_version": command.menu_version,
                    "catalog_version": catalog_version,
                }
            )

        for item in command.items:
            if item.quantity < 1:
                raise ValidationDomainError(
                    "Item quantity must be >= 1",
                    details={"item_id": str(item.id)},
                )
            product = products[item.product_id]
            snap = item.client_snapshot
            server_name = product.name
            server_price = int(product.price)
            server_discount = 0
            server_station_codes = product.station_codes()
            server_station = server_station_codes[0] if server_station_codes else ""
            server_version = int(product.version)

            # Client still sends one kitchen_station_code (Android unchanged).
            # Accept any code from the product's assigned station set.
            station_ok = snap.kitchen_station_code in server_station_codes
            snapshot_mismatch = (
                snap.product_name != server_name
                or snap.unit_price != server_price
                or snap.discount != server_discount
                or not station_ok
            )
            if snapshot_mismatch:
                raise PriceConflictError(
                    details={
                        "item_id": str(item.id),
                        "product_id": str(product.id),
                        "client": {
                            "product_name": snap.product_name,
                            "unit_price": snap.unit_price,
                            "discount": snap.discount,
                            "kitchen_station_code": snap.kitchen_station_code,
                        },
                        "server": {
                            "product_name": server_name,
                            "unit_price": server_price,
                            "discount": server_discount,
                            "kitchen_station_code": server_station,
                            "kitchen_station_codes": server_station_codes,
                        },
                    }
                )

            if snap.menu_version != server_version:
                raise MenuVersionStaleError(
                    details={
                        "item_id": str(item.id),
                        "product_id": str(product.id),
                        "client_menu_version": snap.menu_version,
                        "server_version": server_version,
                    }
                )


def parse_client_created_at(value) -> datetime | None:
    if value in (None, ""):
        return None
    if isinstance(value, datetime):
        return value
    parsed = parse_datetime(str(value))
    if parsed is None:
        raise ValidationDomainError(
            "Invalid client_created_at",
            details={"client_created_at": value},
        )
    return parsed


def build_create_command(data: dict) -> CreateOrderCommand:
    items = []
    for raw in data.get("items") or []:
        snap = raw.get("client_snapshot") or {}
        items.append(
            CreateOrderItemCommand(
                id=UUID(str(raw["id"])),
                product_id=UUID(str(raw["product_id"])),
                quantity=int(raw["quantity"]),
                comment=raw.get("comment") or "",
                client_snapshot=ClientItemSnapshot(
                    product_name=snap.get("product_name") or "",
                    unit_price=int(snap["unit_price"]),
                    discount=int(snap.get("discount", 0)),
                    kitchen_station_code=snap.get("kitchen_station_code") or "",
                    menu_version=int(snap["menu_version"]),
                ),
            )
        )
    return CreateOrderCommand(
        operation_id=UUID(str(data["operation_id"])),
        order_id=UUID(str(data["id"])),
        comment=data.get("comment") or "",
        client_created_at=parse_client_created_at(data.get("client_created_at")),
        menu_version=int(data["menu_version"]),
        bonus_to_spend=int(data.get("bonus_to_spend") or 0),
        promotion_ids=tuple(str(x) for x in (data.get("promotion_ids") or [])),
        items=tuple(items),
        raw_payload=data,
    )
