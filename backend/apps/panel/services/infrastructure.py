from __future__ import annotations

import logging
import time
from dataclasses import dataclass
from datetime import datetime

from django.conf import settings
from django.db import connection
from django.utils import timezone

logger = logging.getLogger(__name__)

@dataclass(frozen=True)
class ComponentHealth:
    name: str
    ok: bool
    latency_ms: float | None
    checked_at: datetime
    detail: str


@dataclass(frozen=True)
class InfrastructureSnapshot:
    django: ComponentHealth
    database: ComponentHealth
    redis: ComponentHealth
    uptime_minutes: int | None


def check_infrastructure() -> InfrastructureSnapshot:
    now = timezone.now()
    started = getattr(settings, "PANEL_STARTED_MONOTONIC", None)
    uptime = int((time.monotonic() - started) // 60) if started is not None else None
    django = ComponentHealth(
        name="Django",
        ok=True,
        latency_ms=0.0,
        checked_at=now,
        detail="process_alive",
    )
    database = _check_database()
    redis = _check_redis()
    return InfrastructureSnapshot(
        django=django,
        database=database,
        redis=redis,
        uptime_minutes=uptime,
    )


def _check_database() -> ComponentHealth:
    started = time.perf_counter()
    checked_at = timezone.now()
    try:
        connection.ensure_connection()
        with connection.cursor() as cursor:
            cursor.execute("SELECT 1")
            cursor.fetchone()
        latency = (time.perf_counter() - started) * 1000.0
        return ComponentHealth(
            name="PostgreSQL",
            ok=True,
            latency_ms=round(latency, 2),
            checked_at=checked_at,
            detail="ok",
        )
    except Exception:
        logger.exception("Panel infrastructure: PostgreSQL check failed")
        return ComponentHealth(
            name="PostgreSQL",
            ok=False,
            latency_ms=None,
            checked_at=checked_at,
            detail="unavailable",
        )


def _check_redis() -> ComponentHealth:
    started = time.perf_counter()
    checked_at = timezone.now()
    try:
        import redis

        client = redis.from_url(
            settings.REDIS_URL,
            socket_connect_timeout=2,
            socket_timeout=2,
        )
        with client:
            ok = client.ping() is True
        latency = (time.perf_counter() - started) * 1000.0
        if not ok:
            logger.error("Panel infrastructure: Redis ping returned unexpected result")
            return ComponentHealth(
                name="Redis",
                ok=False,
                latency_ms=round(latency, 2),
                checked_at=checked_at,
                detail="unavailable",
            )
        return ComponentHealth(
            name="Redis",
            ok=True,
            latency_ms=round(latency, 2),
            checked_at=checked_at,
            detail="ok",
        )
    except Exception:
        logger.exception("Panel infrastructure: Redis check failed")
        return ComponentHealth(
            name="Redis",
            ok=False,
            latency_ms=None,
            checked_at=checked_at,
            detail="unavailable",
        )
