from __future__ import annotations

from dataclasses import dataclass
from datetime import timedelta

from django.db.models import Count, Q
from django.utils import timezone

from apps.devices.models import Device
from apps.panel.constants import DEVICE_ONLINE_WITHIN_SECONDS


@dataclass(frozen=True)
class DeviceStats:
    total: int
    online: int
    never_seen: int


def device_online_condition(*, within_seconds: int = DEVICE_ONLINE_WITHIN_SECONDS) -> Q:
    return Q(
        is_active=True,
        token_revoked_at__isnull=True,
        last_seen_at__isnull=False,
        last_seen_at__gte=timezone.now() - timedelta(seconds=within_seconds),
    )


def collect_device_stats(*, within_seconds: int = DEVICE_ONLINE_WITHIN_SECONDS) -> DeviceStats:
    """
    Online = active device with last_seen_at within [within_seconds].

    Android heartbeat WorkManager period is ≥15 minutes; the default window is
    30 minutes (2×) so a healthy tablet stays online between heartbeats.
    Total and never seen include all registered devices, including disabled ones.
    """
    counts = Device.objects.aggregate(
        total=Count("pk"),
        online=Count("pk", filter=device_online_condition(within_seconds=within_seconds)),
        never_seen=Count("pk", filter=Q(last_seen_at__isnull=True)),
    )
    return DeviceStats(
        total=counts["total"],
        online=counts["online"],
        never_seen=counts["never_seen"],
    )
