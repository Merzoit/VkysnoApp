from __future__ import annotations

import uuid

from django.conf import settings
from django.core.validators import MinValueValidator
from django.db import models


class OrderSource(models.TextChoices):
    INTERNAL_OPERATOR = "INTERNAL_OPERATOR", "Internal operator"


class PaymentStatus(models.TextChoices):
    UNPAID = "UNPAID", "Unpaid"
    PAID = "PAID", "Paid"


class CookingStatus(models.TextChoices):
    NEW = "NEW", "New"
    IN_PROGRESS = "IN_PROGRESS", "In progress"
    READY = "READY", "Ready"
    CANCELLED = "CANCELLED", "Cancelled"


class OrderItemStatus(models.TextChoices):
    NEW = "NEW", "New"
    PREPARING = "PREPARING", "Preparing"
    READY = "READY", "Ready"
    CANCELLED = "CANCELLED", "Cancelled"


class PaymentConfirmationSource(models.TextChoices):
    OPERATOR_MANUAL = "OPERATOR_MANUAL", "Operator manual"


class OrderEventType(models.TextChoices):
    ORDER_CREATED = "ORDER_CREATED", "Order created"
    ORDER_CANCELLED = "ORDER_CANCELLED", "Order cancelled"
    PAYMENT_CONFIRMED = "PAYMENT_CONFIRMED", "Payment confirmed"
    ITEM_STATUS_CHANGED = "ITEM_STATUS_CHANGED", "Item status changed"


class Order(models.Model):
    id = models.UUIDField(primary_key=True, editable=False)
    number = models.BigIntegerField(unique=True, db_index=True)
    source = models.CharField(
        max_length=32,
        choices=OrderSource.choices,
        default=OrderSource.INTERNAL_OPERATOR,
        editable=False,
    )
    create_operation_id = models.UUIDField(unique=True, db_index=True)
    create_request_hash = models.CharField(max_length=64)
    created_at = models.DateTimeField(auto_now_add=True, db_index=True)
    client_created_at = models.DateTimeField(null=True, blank=True)
    customer = models.ForeignKey("customers.Customer", null=True, on_delete=models.PROTECT, related_name="orders")
    customer_match = models.ForeignKey("customers.CustomerMatchRequest", null=True, on_delete=models.PROTECT)
    created_by_device = models.ForeignKey(
        "devices.Device",
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="orders_created",
    )
    created_by_user = models.ForeignKey(
        settings.AUTH_USER_MODEL,
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="orders_created",
    )
    payment_status = models.CharField(
        max_length=16,
        choices=PaymentStatus.choices,
        default=PaymentStatus.UNPAID,
        db_index=True,
    )
    cooking_status = models.CharField(
        max_length=32,
        choices=CookingStatus.choices,
        default=CookingStatus.NEW,
        db_index=True,
    )
    subtotal = models.PositiveIntegerField(validators=[MinValueValidator(0)])
    discount_total = models.PositiveIntegerField(default=0, validators=[MinValueValidator(0)])
    bonus_spent = models.PositiveIntegerField(default=0, validators=[MinValueValidator(0)])
    total = models.PositiveIntegerField(validators=[MinValueValidator(0)])
    comment = models.TextField(blank=True)
    menu_version_snapshot = models.PositiveIntegerField()
    pricing_snapshot = models.JSONField(default=dict, blank=True)
    payment_method = models.CharField(max_length=64, blank=True)
    payment_reference = models.CharField(max_length=128, blank=True)
    paid_at = models.DateTimeField(null=True, blank=True)
    payment_confirmed_by = models.ForeignKey(
        settings.AUTH_USER_MODEL,
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="orders_payment_confirmed",
    )
    payment_confirmation_source = models.CharField(
        max_length=32,
        blank=True,
        choices=PaymentConfirmationSource.choices,
    )
    payment_operation_id = models.UUIDField(null=True, blank=True, unique=True, db_index=True)
    payment_request_hash = models.CharField(max_length=64, blank=True, default="")
    updated_at = models.DateTimeField(auto_now=True)

    class Meta:
        ordering = ["-created_at"]
        indexes = [
            models.Index(fields=["payment_status", "cooking_status"]),
            models.Index(fields=["-created_at", "number"]),
        ]

    def __str__(self) -> str:
        return f"Order #{self.number}"


class OrderItem(models.Model):
    id = models.UUIDField(primary_key=True, editable=False)
    order = models.ForeignKey(Order, on_delete=models.CASCADE, related_name="items")
    product = models.ForeignKey(
        "menu.Product",
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="order_items",
    )
    product_name_snapshot = models.CharField(max_length=128)
    unit_price_snapshot = models.PositiveIntegerField(validators=[MinValueValidator(0)])
    discount_snapshot = models.PositiveIntegerField(default=0, validators=[MinValueValidator(0)])
    kitchen_station_snapshot_code = models.CharField(max_length=32)
    kitchen_station = models.ForeignKey(
        "kitchen.KitchenStation",
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="order_items",
    )
    menu_version_snapshot = models.PositiveIntegerField()
    quantity = models.PositiveIntegerField(validators=[MinValueValidator(1)])
    status = models.CharField(
        max_length=16,
        choices=OrderItemStatus.choices,
        default=OrderItemStatus.NEW,
        db_index=True,
    )
    comment = models.TextField(blank=True)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["created_at"]

    def __str__(self) -> str:
        return f"{self.product_name_snapshot} x{self.quantity}"


class OrderEvent(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    order = models.ForeignKey(Order, on_delete=models.CASCADE, related_name="events")
    event_type = models.CharField(max_length=64, choices=OrderEventType.choices, db_index=True)
    payload = models.JSONField(default=dict, blank=True)
    operation_id = models.UUIDField(null=True, blank=True, unique=True, db_index=True)
    request_hash = models.CharField(max_length=64, blank=True, default="")
    actor_user = models.ForeignKey(
        settings.AUTH_USER_MODEL,
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="order_events",
    )
    actor_device = models.ForeignKey(
        "devices.Device",
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="order_events",
    )
    created_at = models.DateTimeField(auto_now_add=True, db_index=True)

    class Meta:
        ordering = ["created_at"]

    def __str__(self) -> str:
        return f"{self.event_type} @ {self.order_id}"
