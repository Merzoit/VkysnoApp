from __future__ import annotations

from rest_framework import serializers

from apps.menu.models import MenuCategory, Product


class ProductSerializer(serializers.ModelSerializer):
    kitchen_station_code = serializers.CharField(source="kitchen_station.code", read_only=True)
    category_id = serializers.UUIDField(source="category.id", read_only=True)

    class Meta:
        model = Product
        fields = (
            "id",
            "category_id",
            "name",
            "description",
            "price",
            "image_url",
            "kitchen_station_code",
            "prep_time_minutes",
            "sort_order",
            "is_active",
            "is_available",
            "version",
            "updated_at",
        )


class MenuCategorySerializer(serializers.ModelSerializer):
    class Meta:
        model = MenuCategory
        fields = (
            "id",
            "name",
            "description",
            "image_url",
            "sort_order",
            "is_active",
            "version",
            "updated_at",
        )


class MenuCategoryWithProductsSerializer(MenuCategorySerializer):
    products = ProductSerializer(many=True, read_only=True)

    class Meta(MenuCategorySerializer.Meta):
        fields = MenuCategorySerializer.Meta.fields + ("products",)
