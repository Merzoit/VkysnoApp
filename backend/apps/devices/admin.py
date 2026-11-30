from django.contrib import admin

from apps.devices.models import Device, DevicePairingCode


@admin.register(Device)
class DeviceAdmin(admin.ModelAdmin):
    list_display = (
        "name",
        "device_type",
        "role",
        "kitchen_station",
        "is_active",
        "registered_at",
        "last_seen_at",
    )
    list_filter = ("device_type", "is_active")
    search_fields = ("name", "id")
    readonly_fields = ("auth_token_hash", "registered_at", "token_revoked_at")


@admin.register(DevicePairingCode)
class DevicePairingCodeAdmin(admin.ModelAdmin):
    list_display = (
        "id",
        "device_type",
        "kitchen_station",
        "expires_at",
        "used_at",
        "is_revoked",
        "created_by",
    )
    list_filter = ("device_type", "is_revoked")
    readonly_fields = ("code_hash", "used_at", "used_by_device", "created_at")
