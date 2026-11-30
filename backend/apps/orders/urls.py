from django.urls import path

from apps.orders.views import (
    OrderCancelView,
    OrderConfirmPaymentView,
    OrderDetailView,
    OrderListCreateView,
)

urlpatterns = [
    path("", OrderListCreateView.as_view(), name="orders-list-create"),
    path("<uuid:order_id>/", OrderDetailView.as_view(), name="orders-detail"),
    path("<uuid:order_id>/cancel/", OrderCancelView.as_view(), name="orders-cancel"),
    path(
        "<uuid:order_id>/confirm-payment/",
        OrderConfirmPaymentView.as_view(),
        name="orders-confirm-payment",
    ),
]
