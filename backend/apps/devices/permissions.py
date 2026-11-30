from rest_framework.permissions import BasePermission


class HasValidDevice(BasePermission):
    message = "Valid device token required"

    def has_permission(self, request, view) -> bool:
        device = getattr(request, "device", None)
        return device is not None and device.is_token_valid
