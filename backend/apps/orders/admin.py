from django.contrib import admin

from apps.orders.models import Order, OrderEvent, OrderItem


class OrderItemInline(admin.TabularInline):
    model = OrderItem
    extra = 0
    readonly_fields = (
        "id",
        "product",
        "product_name_snapshot",
        "unit_price_snapshot",
        "discount_snapshot",
        "kitchen_station_snapshot_code",
        "kitchen_station",
        "menu_version_snapshot",
        "quantity",
        "status",
        "comment",
        "created_at",
    )
    can_delete = False

    def has_add_permission(self, request, obj=None):
        return False


class OrderEventInline(admin.TabularInline):
    model = OrderEvent
    extra = 0
    readonly_fields = ("id", "event_type", "payload", "actor_user", "actor_device", "created_at")
    can_delete = False

    def has_add_permission(self, request, obj=None):
        return False


@admin.register(Order)
class OrderAdmin(admin.ModelAdmin):
    list_display = (
        "number",
        "id",
        "source",
        "payment_status",
        "cooking_status",
        "total",
        "created_at",
    )
    list_filter = ("payment_status", "cooking_status", "source")
    search_fields = ("id", "number", "comment", "create_operation_id")
    readonly_fields = (
        "id",
        "number",
        "source",
        "create_operation_id",
        "create_request_hash",
        "created_at",
        "client_created_at",
        "created_by_device",
        "created_by_user",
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
        "payment_confirmed_by",
        "payment_confirmation_source",
        "payment_operation_id",
        "payment_request_hash",
        "updated_at",
    )
    inlines = [OrderItemInline, OrderEventInline]
    ordering = ("-created_at",)
