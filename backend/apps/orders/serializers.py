from __future__ import annotations

from rest_framework import serializers

from apps.orders.models import Order, OrderEvent, OrderItem


class ClientSnapshotSerializer(serializers.Serializer):
    product_name = serializers.CharField()
    unit_price = serializers.IntegerField(min_value=0)
    discount = serializers.IntegerField(min_value=0, default=0)
    kitchen_station_code = serializers.CharField()
    menu_version = serializers.IntegerField(min_value=0)


class CreateOrderItemSerializer(serializers.Serializer):
    id = serializers.UUIDField()
    product_id = serializers.UUIDField()
    quantity = serializers.IntegerField(min_value=1)
    comment = serializers.CharField(required=False, allow_blank=True, default="")
    client_snapshot = ClientSnapshotSerializer()


class CreateOrderSerializer(serializers.Serializer):
    operation_id = serializers.UUIDField()
    id = serializers.UUIDField()
    customer_id = serializers.UUIDField(required=False, allow_null=True, default=None)
    customer_local_id = serializers.UUIDField(required=False, allow_null=True)
    comment = serializers.CharField(required=False, allow_blank=True, default="")
    client_created_at = serializers.DateTimeField(required=False, allow_null=True, default=None)
    menu_version = serializers.IntegerField(min_value=0)
    bonus_to_spend = serializers.IntegerField(min_value=0, required=False, default=0)
    promotion_ids = serializers.ListField(
        child=serializers.UUIDField(),
        required=False,
        default=list,
    )
    items = CreateOrderItemSerializer(many=True, allow_empty=False)

    def validate(self, data):
        if data.get("customer_id") and data.get("customer_local_id"):
            raise serializers.ValidationError("Specify either customer_id or customer_local_id.")
        return data


class ConfirmPaymentSerializer(serializers.Serializer):
    operation_id = serializers.UUIDField()
    payment_method = serializers.CharField(max_length=64)
    payment_reference = serializers.CharField(
        required=False, allow_blank=True, default="", max_length=128
    )
    paid_at = serializers.DateTimeField(required=False, allow_null=True, default=None)


class OrderItemSerializer(serializers.ModelSerializer):
    class Meta:
        model = OrderItem
        fields = (
            "id",
            "product_id",
            "product_name_snapshot",
            "unit_price_snapshot",
            "discount_snapshot",
            "kitchen_station_snapshot_code",
            "menu_version_snapshot",
            "quantity",
            "status",
            "comment",
            "created_at",
        )


class OrderEventSerializer(serializers.ModelSerializer):
    class Meta:
        model = OrderEvent
        fields = ("id", "event_type", "payload", "created_at")


class OrderSerializer(serializers.ModelSerializer):
    items = OrderItemSerializer(many=True, read_only=True)
    events = OrderEventSerializer(many=True, read_only=True)

    def to_representation(self, instance):
        data = super().to_representation(instance)
        if instance.customer_id:
            data["customer_id"] = str(instance.customer_id)
        return data

    class Meta:
        model = Order
        fields = (
            "id",
            "number",
            "source",
            "create_operation_id",
            "created_at",
            "client_created_at",
            "created_by_user_id",
            "created_by_device_id",
            "payment_status",
            "cooking_status",
            "subtotal",
            "discount_total",
            "bonus_spent",
            "total",
            "comment",
            "menu_version_snapshot",
            "pricing_snapshot",
            "payment_method",
            "payment_reference",
            "paid_at",
            "payment_confirmed_by_id",
            "payment_confirmation_source",
            "payment_operation_id",
            "items",
            "events",
        )
