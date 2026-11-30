"""Pairing diagnostics: structured logs without secrets."""

from __future__ import annotations

import logging
import uuid
from datetime import timedelta
from unittest.mock import patch

import pytest
from django.contrib.auth import get_user_model
from django.core.cache import cache
from django.utils import timezone
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.devices.models import DeviceType
from apps.devices.services.pairing import create_pairing_code

User = get_user_model()
PAIRING_LOGGER = "apps.devices.pairing"


@pytest.fixture(autouse=True)
def clear_throttle_cache():
    cache.clear()
    yield
    cache.clear()


@pytest.fixture
def admin_user(db):
    return User.objects.create_user(
        username="pair-diag-admin",
        password="secure-pass-123",
        role=Role.objects.get(code=RoleCode.ADMIN),
        is_staff=True,
    )


@pytest.fixture
def pairing_logs(caplog):
    """Attach pytest caplog to pairing logger (Django apps logger has propagate=False)."""
    logger = logging.getLogger(PAIRING_LOGGER)
    handler = caplog.handler
    logger.addHandler(handler)
    prev_level = logger.level
    logger.setLevel(logging.DEBUG)
    with caplog.at_level(logging.DEBUG, logger=PAIRING_LOGGER):
        yield caplog
    logger.removeHandler(handler)
    logger.setLevel(prev_level)


def _pair(code: str, device_id: str | None = None):
    return APIClient().post(
        "/api/v1/devices/pair/",
        {
            "code": code,
            "device_id": device_id or str(uuid.uuid4()),
            "name": "Diag Tablet",
        },
        format="json",
    )


@pytest.mark.django_db
def test_invalid_code_logs_not_found(pairing_logs, admin_user):
    response = _pair("ZZZZ-ZZZZ")
    assert response.status_code == 400
    assert any("reason=code_not_found" in r.message for r in pairing_logs.records)
    assert all("ZZZZ-ZZZZ" not in r.message for r in pairing_logs.records)
    assert all("device_token" not in r.message.lower() for r in pairing_logs.records)


@pytest.mark.django_db
def test_expired_code_logs_expired(pairing_logs, admin_user):
    result = create_pairing_code(
        device_type=DeviceType.OPERATOR,
        created_by=admin_user,
        ttl_minutes=10,
    )
    pairing = result.pairing
    pairing.expires_at = timezone.now() - timedelta(minutes=1)
    pairing.save(update_fields=["expires_at"])

    response = _pair(result.raw_code)
    assert response.status_code == 400
    assert any("reason=code_expired" in r.message for r in pairing_logs.records)
    assert all(result.raw_code not in r.message for r in pairing_logs.records)


@pytest.mark.django_db
def test_used_code_logs_already_used(pairing_logs, admin_user):
    result = create_pairing_code(
        device_type=DeviceType.OPERATOR,
        created_by=admin_user,
        ttl_minutes=10,
    )
    first = _pair(result.raw_code)
    assert first.status_code == 201
    token = first.json()["device_token"]

    again = _pair(result.raw_code)
    assert again.status_code == 400
    assert any("reason=code_already_used" in r.message for r in pairing_logs.records)
    assert all(result.raw_code not in r.message for r in pairing_logs.records)
    assert all(token not in r.message for r in pairing_logs.records)


@pytest.mark.django_db
def test_revoked_code_logs_revoked(pairing_logs, admin_user):
    result = create_pairing_code(
        device_type=DeviceType.OPERATOR,
        created_by=admin_user,
        ttl_minutes=10,
    )
    pairing = result.pairing
    pairing.is_revoked = True
    pairing.save(update_fields=["is_revoked"])

    response = _pair(result.raw_code)
    assert response.status_code == 400
    assert any("reason=code_revoked" in r.message for r in pairing_logs.records)


@pytest.mark.django_db
def test_successful_pairing_does_not_log_secrets(pairing_logs, admin_user):
    result = create_pairing_code(
        device_type=DeviceType.OPERATOR,
        created_by=admin_user,
        ttl_minutes=10,
    )
    response = _pair(result.raw_code)
    assert response.status_code == 201
    token = response.json()["device_token"]
    joined = "\n".join(r.message for r in pairing_logs.records)
    assert result.raw_code not in joined
    assert token not in joined
    assert "device_token" not in joined


@pytest.mark.django_db
def test_serializer_invalid_logs_field_names_not_values(pairing_logs):
    response = APIClient().post(
        "/api/v1/devices/pair/",
        {"code": "AB12-CD34"},  # missing device_id / name
        format="json",
    )
    assert response.status_code == 400
    assert any("reason=serializer_invalid" in r.message for r in pairing_logs.records)
    assert any("fields=" in r.message for r in pairing_logs.records)
    assert all("AB12-CD34" not in r.message for r in pairing_logs.records)


@pytest.mark.django_db
def test_unexpected_exception_logs_error_with_traceback(pairing_logs, admin_user):
    result = create_pairing_code(
        device_type=DeviceType.OPERATOR,
        created_by=admin_user,
        ttl_minutes=10,
    )
    client = APIClient(raise_request_exception=False)
    with patch(
        "apps.devices.serializers.generate_device_token",
        side_effect=RuntimeError("boom-diag"),
    ):
        response = client.post(
            "/api/v1/devices/pair/",
            {
                "code": result.raw_code,
                "device_id": str(uuid.uuid4()),
                "name": "Diag Tablet",
            },
            format="json",
        )
    assert response.status_code == 500
    assert any("PAIRING_FAILED" in r.message for r in pairing_logs.records)
    assert any(r.exc_info is not None for r in pairing_logs.records)
    assert all(result.raw_code not in r.message for r in pairing_logs.records)
