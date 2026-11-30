from rest_framework.throttling import SimpleRateThrottle


class _DevicePairThrottleBase(SimpleRateThrottle):
    """IP-based throttle for anonymous device registration."""

    def get_cache_key(self, request, view):
        return self.cache_format % {
            "scope": self.scope,
            "ident": self.get_ident(request),
        }


class DevicePairRateThrottle(_DevicePairThrottleBase):
    """Hourly cap against pairing-code brute force (LAN POS)."""

    scope = "device_pair"


class DevicePairBurstThrottle(_DevicePairThrottleBase):
    """Short-window burst limit for /devices/pair/."""

    scope = "device_pair_burst"
