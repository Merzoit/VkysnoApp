from django.urls import path

from apps.kitchen.views import (
    KitchenItemDetailView,
    KitchenItemStatusView,
    KitchenOrderItemsView,
)

urlpatterns = [
    path("orders/", KitchenOrderItemsView.as_view(), name="kitchen-orders"),
    path("items/<uuid:item_id>/", KitchenItemDetailView.as_view(), name="kitchen-item-detail"),
    path(
        "items/<uuid:item_id>/status/",
        KitchenItemStatusView.as_view(),
        name="kitchen-item-status",
    ),
]
