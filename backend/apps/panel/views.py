import logging

from django.contrib.auth.views import LoginView
from django.db import DatabaseError
from django.shortcuts import render
from django.urls import reverse_lazy
from django.views.decorators.cache import never_cache
from django.views.decorators.http import require_safe

from apps.core.models import AuditLog

from .access import panel_admin_required
from .constants import DEVICE_ONLINE_WITHIN_SECONDS, PENDING_SECTIONS
from .forms import PanelAuthenticationForm
from .services.device_stats import collect_device_stats
from .services.infrastructure import check_infrastructure

logger = logging.getLogger(__name__)


class PanelLogin(LoginView):
    template_name = "panel/login.html"
    authentication_form = PanelAuthenticationForm
    next_page = reverse_lazy("panel:dashboard")


@never_cache
@require_safe
@panel_admin_required
def dashboard(request):
    health = check_infrastructure()
    devices = events = None
    if health.database.ok:
        try:
            devices = collect_device_stats()
        except DatabaseError:
            logger.exception("Could not load panel device counts")
        try:
            events = list(AuditLog.objects.values("action", "entity_type", "created_at")[:10])
        except DatabaseError:
            logger.exception("Could not load panel audit events")

    return render(request, "panel/dashboard.html", {
        "title": "Главная",
        "pending_sections": PENDING_SECTIONS,
        "health": health,
        "components": (health.django, health.database, health.redis),
        "devices": devices,
        "online_minutes": DEVICE_ONLINE_WITHIN_SECONDS // 60,
        "events": events,
    })
