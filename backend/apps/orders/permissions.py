from __future__ import annotations

from rest_framework.permissions import BasePermission

from apps.accounts.models import RoleCode
from apps.devices.permissions import HasValidDevice


class IsOperatorWithDevice(BasePermission):
    """OPERATOR or ADMIN user JWT plus an active paired device token."""

    message = "OPERATOR/ADMIN JWT and valid device token required."

    def has_permission(self, request, view) -> bool:
        user = request.user
        if not user or not user.is_authenticated:
            return False
        if not user.is_superuser:
            role = getattr(user, "role", None)
            if role is None or role.code not in (RoleCode.ADMIN, RoleCode.OPERATOR):
                return False
        return HasValidDevice().has_permission(request, view)
