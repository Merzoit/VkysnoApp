from __future__ import annotations

from rest_framework.permissions import BasePermission

from apps.devices.permissions import HasValidDevice


class IsAuthenticatedOrRegisteredDevice(BasePermission):
    """Allow JWT user or a paired device with valid device token."""

    message = "Authentication credentials or valid device token required."

    def has_permission(self, request, view) -> bool:
        user = request.user
        if user and user.is_authenticated:
            return True
        return HasValidDevice().has_permission(request, view)
