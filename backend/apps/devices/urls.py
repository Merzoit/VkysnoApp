from django.urls import path

from apps.devices.views import (
    CreatePairingCodeView,
    DeviceListView,
    HeartbeatView,
    PairDeviceView,
    RevokeDeviceView,
)

urlpatterns = [
    path("", DeviceListView.as_view(), name="device-list"),
    path("pairing-codes/", CreatePairingCodeView.as_view(), name="device-pairing-codes"),
    path("pair/", PairDeviceView.as_view(), name="device-pair"),
    path("heartbeat/", HeartbeatView.as_view(), name="device-heartbeat"),
    path("<uuid:device_id>/revoke/", RevokeDeviceView.as_view(), name="device-revoke"),
]
