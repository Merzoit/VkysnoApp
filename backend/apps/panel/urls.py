from django.contrib.auth.views import LogoutView
from django.urls import path

from . import management_views, menu_views, order_views, views
from .access import panel_admin_required

app_name = "panel"

urlpatterns = [
    path("", views.dashboard, name="dashboard"),
    path("login/", views.PanelLogin.as_view(), name="login"),
    path("logout/", panel_admin_required(LogoutView.as_view(next_page="panel:login")), name="logout"),
    path("devices/", management_views.devices, name="devices"),
    path("devices/<uuid:pk>/", management_views.device_detail, name="device"),
    path("devices/<uuid:pk>/actions/<str:action>/", management_views.device_action, name="device_action"),
    path("devices/pairing/", management_views.pairing_codes, name="pairing_codes"),
    path("devices/pairing/new/", management_views.pairing_create, name="pairing_create"),
    path("devices/pairing/<uuid:pk>/revoke/", management_views.pairing_revoke, name="pairing_revoke"),
    path("employees/", management_views.employees, name="employees"),
    path("employees/new/", management_views.employee_create, name="employee_create"),
    path("employees/<uuid:pk>/edit/", management_views.employee_edit, name="employee_edit"),
    path("employees/<uuid:pk>/password/", management_views.employee_password, name="employee_password"),
    path("menu/", menu_views.categories, name="menu_categories"),
    path("menu/categories/new/", menu_views.category_form, name="menu_category_create"),
    path("menu/categories/<uuid:pk>/edit/", menu_views.category_form, name="menu_category_edit"),
    path("menu/products/", menu_views.products, name="menu_products"),
    path("menu/products/new/", menu_views.product_form, name="menu_product_create"),
    path("menu/products/<uuid:pk>/edit/", menu_views.product_form, name="menu_product_edit"),
    path("orders/", order_views.orders, name="orders"),
    path("orders/<uuid:pk>/", order_views.order_detail, name="order"),
]
