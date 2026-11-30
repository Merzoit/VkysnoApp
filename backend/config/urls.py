from django.contrib import admin
from django.urls import include, path

urlpatterns = [
    path("admin/", admin.site.urls),
    path("api/health/", include("apps.core.urls_health")),
    path("api/v1/", include("apps.core.urls_api")),
]
