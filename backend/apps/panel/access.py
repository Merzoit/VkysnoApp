from __future__ import annotations

from functools import wraps

from django.contrib.auth.views import redirect_to_login
from django.http import HttpResponseForbidden

from apps.accounts.models import RoleCode


def user_is_panel_admin(user) -> bool:
    if user is None or not user.is_authenticated or not user.is_active:
        return False
    role = getattr(user, "role", None)
    return role is not None and role.code == RoleCode.ADMIN


def panel_admin_required(view_func):
    """Require authenticated ADMIN role (not merely is_staff)."""

    @wraps(view_func)
    def _wrapped(request, *args, **kwargs):
        user = request.user
        if not user.is_authenticated:
            return redirect_to_login(request.get_full_path(), login_url="panel:login")
        if not user_is_panel_admin(user):
            return HttpResponseForbidden("Доступ только для роли ADMIN.")
        return view_func(request, *args, **kwargs)

    return _wrapped
