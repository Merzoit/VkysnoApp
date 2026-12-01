from django.contrib.auth.views import LogoutView
from django.urls import path

from . import views
from .access import panel_admin_required

app_name = "panel"

urlpatterns = [
    path("", views.dashboard, name="dashboard"),
    path("login/", views.PanelLogin.as_view(), name="login"),
    path("logout/", panel_admin_required(LogoutView.as_view(next_page="panel:login")), name="logout"),
]
