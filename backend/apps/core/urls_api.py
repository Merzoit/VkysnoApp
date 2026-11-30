from django.urls import include, path

urlpatterns = [
    path("auth/", include("apps.accounts.urls")),
    path("devices/", include("apps.devices.urls")),
    path("menu/", include("apps.menu.urls")),
    path("orders/", include("apps.orders.urls")),
    path("kitchen/", include("apps.kitchen.urls")),
]
