from django.core.cache import caches
from rest_framework.throttling import SimpleRateThrottle


class CustomerThrottle(SimpleRateThrottle):
    def allow_request(self, request, view):
        key = self.get_cache_key(request, view)
        if key is None:
            return True
        now = self.timer()
        slot = int(now // self.duration)
        self.retry_after = self.duration - now % self.duration
        counter = f"{key}:{slot}"
        cache = caches["customer_throttling"]
        cache.add(counter, 0, self.duration * 2)
        return cache.incr(counter) <= self.num_requests

    def wait(self):
        return self.retry_after


class CustomerNetworkThrottle(CustomerThrottle):
    rate = "60/min"
    scope = "customer_network"

    def get_cache_key(self, request, view):
        return self.cache_format % {"scope": self.scope, "ident": request.META.get("REMOTE_ADDR", "")}


class CustomerPOSThrottle(CustomerThrottle):
    rate = "40/min"
    scope = "customer_pos"

    def get_cache_key(self, request, view):
        device = getattr(request, "device", None)
        if device is None:
            return None
        return self.cache_format % {"scope": self.scope, "ident": device.pk}
