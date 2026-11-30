from __future__ import annotations

from django.conf import settings
from django.db import connection
from django.core.cache import cache
from rest_framework.permissions import AllowAny
from rest_framework.response import Response
from rest_framework.views import APIView
import redis


class HealthView(APIView):
    """Public liveness/readiness probe. Never exposes secrets."""

    authentication_classes = []
    permission_classes = [AllowAny]

    def get(self, request):
        checks = {
            "database": self._check_database(),
            "redis": self._check_redis(),
        }
        healthy = all(checks.values())
        return Response(
            {
                "status": "ok" if healthy else "degraded",
                "checks": checks,
            },
            status=200 if healthy else 503,
        )

    @staticmethod
    def _check_database() -> bool:
        try:
            connection.ensure_connection()
            with connection.cursor() as cursor:
                cursor.execute("SELECT 1")
                cursor.fetchone()
            return True
        except Exception:
            return False

    @staticmethod
    def _check_redis() -> bool:
        try:
            client = redis.from_url(settings.REDIS_URL, socket_connect_timeout=2)
            return client.ping() is True
        except Exception:
            # Fallback: Django cache is not Redis by default; only REDIS_URL matters for Channels.
            try:
                cache.set("healthcheck", "1", 5)
                return cache.get("healthcheck") == "1"
            except Exception:
                return False
