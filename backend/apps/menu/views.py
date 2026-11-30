from __future__ import annotations

from django.db.models import Prefetch
from rest_framework.generics import ListAPIView
from rest_framework.response import Response
from rest_framework.views import APIView

from apps.kitchen.models import KitchenStation
from apps.menu.models import MenuCategory, Product
from apps.menu.permissions import IsAuthenticatedOrRegisteredDevice
from apps.menu.serializers import (
    MenuCategorySerializer,
    MenuCategoryWithProductsSerializer,
    ProductSerializer,
)


def _catalog_products_qs():
    return Product.objects.filter(
        is_active=True,
        is_available=True,
        category__is_active=True,
    ).select_related("kitchen_station", "category").prefetch_related("kitchen_stations")


class MenuSnapshotView(APIView):
    """Active categories with nested active+available products, sorted."""

    permission_classes = [IsAuthenticatedOrRegisteredDevice]

    def get(self, request):
        products_qs = _catalog_products_qs().order_by("sort_order", "name")
        categories = (
            MenuCategory.objects.filter(is_active=True)
            .order_by("sort_order", "name")
            .prefetch_related(Prefetch("products", queryset=products_qs))
        )
        data = MenuCategoryWithProductsSerializer(categories, many=True).data
        return Response({"categories": data})


class MenuCategoryListView(ListAPIView):
    permission_classes = [IsAuthenticatedOrRegisteredDevice]
    serializer_class = MenuCategorySerializer

    def get_queryset(self):
        return MenuCategory.objects.filter(is_active=True).order_by("sort_order", "name")


class ProductListView(ListAPIView):
    permission_classes = [IsAuthenticatedOrRegisteredDevice]
    serializer_class = ProductSerializer

    def get_queryset(self):
        qs = _catalog_products_qs().order_by("sort_order", "name")
        category_id = self.request.query_params.get("category")
        if category_id:
            qs = qs.filter(category_id=category_id)
        return qs


class KitchenStationListView(APIView):
    """Read-only station list for menu/order UIs."""

    permission_classes = [IsAuthenticatedOrRegisteredDevice]

    def get(self, request):
        stations = KitchenStation.objects.filter(is_active=True).order_by("sort_order", "code")
        payload = [
            {
                "id": str(s.id),
                "code": s.code,
                "name": s.name,
                "sort_order": s.sort_order,
            }
            for s in stations
        ]
        return Response({"stations": payload})
