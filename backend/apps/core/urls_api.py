from django.urls import include, path

from apps.customers.urls import admin_patterns as customer_admin_patterns

urlpatterns = [
    path("auth/", include("apps.accounts.urls")),
    path("devices/", include("apps.devices.urls")),
    path("menu/", include("apps.menu.urls")),
    path("orders/", include("apps.orders.urls")),
    path("kitchen/", include("apps.kitchen.urls")),
    path("customers/", include("apps.customers.urls")),
    path("panel/customers/", include(customer_admin_patterns)),
]
