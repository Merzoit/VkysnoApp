from __future__ import annotations

from rest_framework import serializers

from apps.orders.models import OrderItem, OrderItemStatus


class KitchenItemSerializer(serializers.ModelSerializer):
    order_number = serializers.IntegerField(source="order.number", read_only=True)
    product_name = serializers.CharField(source="product_name_snapshot", read_only=True)

    class Meta:
        model = OrderItem
        fields = (
            "id",
            "order_id",
            "order_number",
            "product_name",
            "quantity",
            "comment",
            "status",
            "created_at",
        )


class KitchenStatusUpdateSerializer(serializers.Serializer):
    status = serializers.ChoiceField(choices=OrderItemStatus.choices)
    operation_id = serializers.UUIDField()
