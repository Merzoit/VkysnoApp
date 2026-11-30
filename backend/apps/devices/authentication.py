from __future__ import annotations

from django.utils import timezone
from rest_framework import authentication, exceptions

from apps.devices.models import Device


class DeviceTokenAuthentication(authentication.BaseAuthentication):
    """Authenticate registered tablets via X-Device-Id + X-Device-Token."""

    header_id = "HTTP_X_DEVICE_ID"
    header_token = "HTTP_X_DEVICE_TOKEN"

    def authenticate(self, request):
        device_id = request.META.get(self.header_id)
        device_token = request.META.get(self.header_token)
        if not device_id and not device_token:
            return None
        if not device_id or not device_token:
            raise exceptions.AuthenticationFailed("Both X-Device-Id and X-Device-Token are required")

        try:
            device = Device.objects.select_related("role", "kitchen_station").get(id=device_id)
        except (Device.DoesNotExist, ValueError) as exc:
            raise exceptions.AuthenticationFailed("Unknown device") from exc

        if not device.verify_token(device_token):
            raise exceptions.AuthenticationFailed("Invalid or revoked device token")

        Device.objects.filter(pk=device.pk).update(last_seen_at=timezone.now())
        request.device = device
        # Device auth does not imply a user; JWT may still authenticate a user.
        return None
