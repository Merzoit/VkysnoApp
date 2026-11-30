from django.urls import path

from apps.kitchen.views import (
    KitchenItemDetailView,
    KitchenItemStatusView,
    KitchenOrderItemsView,
    KitchenTaskDetailView,
    KitchenTaskStatusView,
)

urlpatterns = [
    path("orders/", KitchenOrderItemsView.as_view(), name="kitchen-orders"),
    path("items/<uuid:item_id>/", KitchenItemDetailView.as_view(), name="kitchen-item-detail"),
    path(
        "items/<uuid:item_id>/status/",
        KitchenItemStatusView.as_view(),
        name="kitchen-item-status",
    ),
    path("tasks/<uuid:task_id>/", KitchenTaskDetailView.as_view(), name="kitchen-task-detail"),
    path(
        "tasks/<uuid:task_id>/status/",
        KitchenTaskStatusView.as_view(),
        name="kitchen-task-status",
    ),
]
