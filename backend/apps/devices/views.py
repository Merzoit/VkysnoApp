from __future__ import annotations

from django.utils import timezone
from rest_framework import serializers as drf_serializers
from rest_framework import status
from rest_framework.exceptions import ValidationError as DrfValidationError
from rest_framework.generics import ListAPIView, get_object_or_404
from rest_framework.permissions import AllowAny, IsAuthenticated
from rest_framework.response import Response
from rest_framework.views import APIView

from apps.core.permissions import IsAdminRole, IsOperatorRole
from apps.devices.models import Device
from apps.devices.pairing_diagnostics import (
    log_pairing_rejected,
    log_pairing_unexpected,
    safe_error_field_names,
)
from apps.devices.permissions import HasValidDevice
from apps.devices.serializers import (
    CreatePairingCodeSerializer,
    DeviceSerializer,
    HeartbeatSerializer,
    PairDeviceSerializer,
)
from apps.devices.throttling import DevicePairBurstThrottle, DevicePairRateThrottle


class DeviceListView(ListAPIView):
    queryset = Device.objects.select_related("role", "kitchen_station").all()
    serializer_class = DeviceSerializer
    permission_classes = [IsAuthenticated, IsOperatorRole]


class CreatePairingCodeView(APIView):
    permission_classes = [IsAuthenticated, IsAdminRole]

    def post(self, request):
        serializer = CreatePairingCodeSerializer(data=request.data, context={"request": request})
        serializer.is_valid(raise_exception=True)
        pairing = serializer.save()
        return Response(
            {
                "id": str(pairing.id),
                "code": pairing._raw_code,  # noqa: SLF001
                "expires_at": pairing.expires_at,
                "device_type": pairing.device_type,
                "kitchen_station_code": (
                    pairing.kitchen_station.code if pairing.kitchen_station_id else None
                ),
            },
            status=status.HTTP_201_CREATED,
        )


class PairDeviceView(APIView):
    authentication_classes = []
    permission_classes = [AllowAny]
    throttle_classes = [DevicePairBurstThrottle, DevicePairRateThrottle]

    def post(self, request):
        serializer = PairDeviceSerializer(data=request.data)
        if not serializer.is_valid():
            # Field names only — error values may echo user input.
            log_pairing_rejected(
                stage="input_validation",
                reason="serializer_invalid",
                fields=",".join(safe_error_field_names(serializer.errors)),
            )
            raise DrfValidationError(serializer.errors)
        try:
            device = serializer.save()
        except (DrfValidationError, drf_serializers.ValidationError):
            # Already logged in PairDeviceSerializer.create with specific reason.
            raise
        except Exception:
            # Never include request.data (contains plaintext pairing code).
            device_id = request.data.get("device_id") if hasattr(request.data, "get") else None
            log_pairing_unexpected(stage="handler", device_id=device_id)
            raise
        return Response(
            {
                "device": DeviceSerializer(device).data,
                "device_token": device._raw_token,  # noqa: SLF001
            },
            status=status.HTTP_201_CREATED,
        )


class RevokeDeviceView(APIView):
    permission_classes = [IsAuthenticated, IsAdminRole]

    def post(self, request, device_id):
        device = get_object_or_404(Device, id=device_id)
        device.revoke_token()
        return Response(DeviceSerializer(device).data)


class HeartbeatView(APIView):
    permission_classes = [HasValidDevice]

    def post(self, request):
        serializer = HeartbeatSerializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        device: Device = request.device
        updates = {"last_seen_at": timezone.now()}
        app_version = serializer.validated_data.get("app_version")
        if app_version is not None:
            updates["app_version"] = app_version
        Device.objects.filter(pk=device.pk).update(**updates)
        device.refresh_from_db()
        return Response(DeviceSerializer(device).data)
