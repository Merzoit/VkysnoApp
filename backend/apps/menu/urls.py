from django.urls import path

from apps.menu.views import (
    KitchenStationListView,
    MenuCategoryListView,
    MenuSnapshotView,
    ProductListView,
)

urlpatterns = [
    path("", MenuSnapshotView.as_view(), name="menu-snapshot"),
    path("categories/", MenuCategoryListView.as_view(), name="menu-categories"),
    path("products/", ProductListView.as_view(), name="menu-products"),
    path("stations/", KitchenStationListView.as_view(), name="menu-stations"),
]
