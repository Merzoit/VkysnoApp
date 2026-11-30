from __future__ import annotations

import uuid

from django.conf import settings
from django.db import models


class KitchenStation(models.Model):
    """Culinary station / direction (HOT, COLD, GRILL, …)."""

    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    code = models.CharField(max_length=32, unique=True)
    name = models.CharField(max_length=128)
    sort_order = models.PositiveIntegerField(default=0)
    is_active = models.BooleanField(default=True)
    version = models.PositiveIntegerField(default=1)
    updated_at = models.DateTimeField(auto_now=True)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["sort_order", "code"]

    def __str__(self) -> str:
        return self.code


class KitchenTask(models.Model):
    """
    Independent cook work for one OrderItem at one KitchenStation.

    A multi-station dish yields one OrderItem and N KitchenTasks.
    READY on the OrderItem requires ALL of its tasks to be READY.
    """

    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    order_item = models.ForeignKey(
        "orders.OrderItem",
        on_delete=models.CASCADE,
        related_name="kitchen_tasks",
    )
    kitchen_station = models.ForeignKey(
        KitchenStation,
        on_delete=models.PROTECT,
        related_name="kitchen_tasks",
        null=True,
        blank=True,
    )
    kitchen_station_snapshot_code = models.CharField(max_length=32, db_index=True)
    status = models.CharField(
        max_length=16,
        # Values mirror orders.OrderItemStatus (avoid circular import at class body).
        default="NEW",
        db_index=True,
    )
    created_at = models.DateTimeField(auto_now_add=True, db_index=True)
    updated_at = models.DateTimeField(auto_now=True)

    class Meta:
        ordering = ["created_at", "id"]
        constraints = [
            models.UniqueConstraint(
                fields=["order_item", "kitchen_station_snapshot_code"],
                name="uniq_kitchen_task_item_station_code",
            ),
        ]
        indexes = [
            models.Index(fields=["kitchen_station_snapshot_code", "status"]),
            models.Index(fields=["status", "created_at"]),
        ]

    def __str__(self) -> str:
        return f"KitchenTask<{self.kitchen_station_snapshot_code}:{self.status}>"


class KitchenStatusIdempotencyReceipt(models.Model):
    """
    Idempotency record for every kitchen status request, including no-ops.

    Real status transitions also write OrderEvent; no-ops only write a receipt
    so operation_id cannot be reused with a different payload.
    """

    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    operation_id = models.UUIDField(unique=True, db_index=True)
    request_hash = models.CharField(max_length=64)
    order_item = models.ForeignKey(
        "orders.OrderItem",
        on_delete=models.CASCADE,
        related_name="kitchen_status_receipts",
    )
    kitchen_task = models.ForeignKey(
        KitchenTask,
        on_delete=models.CASCADE,
        related_name="status_receipts",
        null=True,
        blank=True,
    )
    target_status = models.CharField(max_length=16)
    status_changed = models.BooleanField(default=False)
    actor_user = models.ForeignKey(
        settings.AUTH_USER_MODEL,
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="kitchen_status_receipts",
    )
    actor_device = models.ForeignKey(
        "devices.Device",
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="kitchen_status_receipts",
    )
    created_at = models.DateTimeField(auto_now_add=True, db_index=True)

    class Meta:
        ordering = ["-created_at"]

    def __str__(self) -> str:
        return f"{self.operation_id} → {self.target_status}"
