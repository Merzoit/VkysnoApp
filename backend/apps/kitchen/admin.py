from django.contrib import admin

from apps.kitchen.models import KitchenStation, KitchenStatusIdempotencyReceipt, KitchenTask


@admin.register(KitchenStation)
class KitchenStationAdmin(admin.ModelAdmin):
    list_display = ("code", "name", "sort_order", "is_active", "version")
    list_filter = ("is_active",)
    search_fields = ("code", "name")
    ordering = ("sort_order", "code")


@admin.register(KitchenTask)
class KitchenTaskAdmin(admin.ModelAdmin):
    list_display = (
        "id",
        "order_item",
        "kitchen_station_snapshot_code",
        "status",
        "created_at",
        "updated_at",
    )
    list_filter = ("status", "kitchen_station_snapshot_code")
    search_fields = ("id", "order_item__id", "kitchen_station_snapshot_code")
    readonly_fields = ("id", "created_at", "updated_at")


@admin.register(KitchenStatusIdempotencyReceipt)
class KitchenStatusIdempotencyReceiptAdmin(admin.ModelAdmin):
    list_display = (
        "operation_id",
        "order_item",
        "kitchen_task",
        "target_status",
        "status_changed",
        "created_at",
    )
    list_filter = ("target_status", "status_changed")
    search_fields = ("operation_id",)
    readonly_fields = (
        "id",
        "operation_id",
        "request_hash",
        "order_item",
        "kitchen_task",
        "target_status",
        "status_changed",
        "actor_user",
        "actor_device",
        "created_at",
    )

    def has_add_permission(self, request):
        return False

    def has_change_permission(self, request, obj=None):
        return False

    def has_delete_permission(self, request, obj=None):
        return False
