from __future__ import annotations

from django.utils import timezone
from rest_framework import status
from rest_framework.generics import ListAPIView, get_object_or_404
from rest_framework.permissions import AllowAny, IsAuthenticated
from rest_framework.response import Response
from rest_framework.views import APIView

from apps.core.permissions import IsAdminRole, IsOperatorRole
from apps.devices.models import Device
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
        serializer.is_valid(raise_exception=True)
        device = serializer.save()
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
