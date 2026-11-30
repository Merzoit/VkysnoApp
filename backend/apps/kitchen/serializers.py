from __future__ import annotations

from rest_framework import serializers

from apps.kitchen.models import KitchenTask
from apps.orders.models import OrderItemStatus


class KitchenTaskSerializer(serializers.ModelSerializer):
    """Kitchen board / detail payload (task-centric, Stage 7.0)."""

    task_id = serializers.UUIDField(source="id", read_only=True)
    order_item_id = serializers.UUIDField(read_only=True)
    order_id = serializers.UUIDField(source="order_item.order_id", read_only=True)
    order_number = serializers.IntegerField(source="order_item.order.number", read_only=True)
    product_name = serializers.CharField(
        source="order_item.product_name_snapshot", read_only=True
    )
    quantity = serializers.IntegerField(source="order_item.quantity", read_only=True)
    comment = serializers.CharField(source="order_item.comment", read_only=True)
    kitchen_station_code = serializers.CharField(
        source="kitchen_station_snapshot_code", read_only=True
    )

    class Meta:
        model = KitchenTask
        fields = (
            "id",
            "task_id",
            "order_item_id",
            "order_id",
            "order_number",
            "product_name",
            "quantity",
            "comment",
            "status",
            "created_at",
            "kitchen_station_code",
        )


# Backward-compatible alias for imports/tests.
KitchenItemSerializer = KitchenTaskSerializer


class KitchenStatusUpdateSerializer(serializers.Serializer):
    status = serializers.ChoiceField(choices=OrderItemStatus.choices)
    operation_id = serializers.UUIDField()
