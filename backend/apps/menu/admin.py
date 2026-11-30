from django.contrib import admin

from apps.menu.models import MenuCategory, Product


@admin.register(MenuCategory)
class MenuCategoryAdmin(admin.ModelAdmin):
    list_display = ("name", "sort_order", "is_active", "version", "updated_at")
    list_filter = ("is_active",)
    search_fields = ("name", "description")
    list_editable = ("sort_order", "is_active")
    ordering = ("sort_order", "name")


@admin.register(Product)
class ProductAdmin(admin.ModelAdmin):
    list_display = (
        "name",
        "category",
        "kitchen_station",
        "price_rubles",
        "sort_order",
        "is_active",
        "is_available",
        "updated_at",
    )
    list_filter = ("category", "kitchen_station", "is_active", "is_available")
    search_fields = ("name", "description")
    list_editable = ("sort_order", "is_active", "is_available")
    autocomplete_fields = ("category", "kitchen_station")
    filter_horizontal = ("kitchen_stations",)
    ordering = ("category", "sort_order", "name")

    @admin.display(description="Price", ordering="price")
    def price_rubles(self, obj: Product) -> str:
        return obj.price_display
