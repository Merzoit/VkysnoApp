from __future__ import annotations

from rest_framework.permissions import BasePermission

from apps.accounts.models import RoleCode
from apps.devices.models import DeviceType
from apps.devices.permissions import HasValidDevice


class IsKitchenWithStationDevice(BasePermission):
    """
    KITCHEN user JWT + active paired kitchen device with an assigned station.

    ADMIN/OPERATOR are explicitly denied on kitchen endpoints.
    """

    message = "KITCHEN JWT, valid kitchen device token, and assigned station required."

    def has_permission(self, request, view) -> bool:
        user = request.user
        if not user or not user.is_authenticated:
            return False
        role = getattr(user, "role", None)
        if role is None or role.code != RoleCode.KITCHEN:
            return False
        if not HasValidDevice().has_permission(request, view):
            return False
        device = getattr(request, "device", None)
        if device is None:
            return False
        if device.device_type != DeviceType.KITCHEN:
            return False
        if device.kitchen_station_id is None:
            return False
        return True
