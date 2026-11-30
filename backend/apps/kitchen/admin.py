from django.contrib import admin

from apps.kitchen.models import KitchenStation


@admin.register(KitchenStation)
class KitchenStationAdmin(admin.ModelAdmin):
    list_display = ("code", "name", "sort_order", "is_active", "version")
    list_filter = ("is_active",)
    search_fields = ("code", "name")
    ordering = ("sort_order", "code")
