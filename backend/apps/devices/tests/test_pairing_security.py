from __future__ import annotations

import threading
import uuid
from datetime import timedelta
from pathlib import Path

import pytest
import yaml
from django.contrib.auth import get_user_model
from django.core.cache import cache
from django.utils import timezone
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.devices.models import Device, DevicePairingCode, hash_secret
from apps.devices.serializers import DEVICE_EXISTS_ERROR, PAIRING_CODE_ERROR

User = get_user_model()


def _compose_file() -> Path:
    candidates = [
        Path("/run/vkysno/docker-compose.yml"),  # mounted in Docker Compose
        Path(__file__).resolve().parents[4] / "docker-compose.yml",  # host repo root
        Path.cwd() / "docker-compose.yml",
        Path.cwd().parent / "docker-compose.yml",
    ]
    for path in candidates:
        if path.is_file():
            return path
    raise FileNotFoundError("docker-compose.yml not found for security config test")


@pytest.fixture
def admin_client(db):
    user = User.objects.create_user(
        username="admin-sec",
        password="secure-pass-123",
        role=Role.objects.get(code=RoleCode.ADMIN),
        is_staff=True,
    )
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": "admin-sec", "password": "secure-pass-123"},
        format="json",
    )
    client.credentials(HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}")
    client.user = user
    return client


@pytest.fixture(autouse=True)
def clear_throttle_cache():
    cache.clear()
    yield
    cache.clear()


def _create_pairing_code(admin_client, **extra):
    payload = {"device_type": "OPERATOR", "ttl_minutes": 15, **extra}
    response = admin_client.post("/api/v1/devices/pairing-codes/", payload, format="json")
    assert response.status_code == 201, response.content
    return response.json()["code"]


@pytest.mark.django_db
def test_reuse_pairing_code_rejected(admin_client):
    code = _create_pairing_code(admin_client)
    first = APIClient().post(
        "/api/v1/devices/pair/",
        {"code": code, "device_id": str(uuid.uuid4()), "name": "A"},
        format="json",
    )
    assert first.status_code == 201

    second = APIClient().post(
        "/api/v1/devices/pair/",
        {"code": code, "device_id": str(uuid.uuid4()), "name": "B"},
        format="json",
    )
    assert second.status_code == 400
    assert PAIRING_CODE_ERROR in str(second.json())


@pytest.mark.django_db
def test_expired_pairing_code_rejected(admin_client):
    code = _create_pairing_code(admin_client)
    pairing = DevicePairingCode.objects.get(code_hash=hash_secret(code))
    pairing.expires_at = timezone.now() - timedelta(minutes=1)
    pairing.save(update_fields=["expires_at"])

    response = APIClient().post(
        "/api/v1/devices/pair/",
        {"code": code, "device_id": str(uuid.uuid4()), "name": "Late"},
        format="json",
    )
    assert response.status_code == 400
    body = str(response.json())
    assert PAIRING_CODE_ERROR in body
    assert "expired" not in body.lower()


@pytest.mark.django_db(transaction=True)
def test_concurrent_pair_only_one_succeeds(admin_client):
    code = _create_pairing_code(admin_client)
    results: list[int] = []
    barrier = threading.Barrier(2)

    def worker(device_id: str) -> None:
        client = APIClient()
        barrier.wait(timeout=5)
        response = client.post(
            "/api/v1/devices/pair/",
            {"code": code, "device_id": device_id, "name": f"Tablet-{device_id[:8]}"},
            format="json",
        )
        results.append(response.status_code)

    threads = [
        threading.Thread(target=worker, args=(str(uuid.uuid4()),)),
        threading.Thread(target=worker, args=(str(uuid.uuid4()),)),
    ]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join(timeout=15)

    assert sorted(results) == [201, 400]
    assert Device.objects.count() == 1
    assert DevicePairingCode.objects.filter(used_at__isnull=False).count() == 1


@pytest.mark.django_db
def test_existing_device_id_not_overwritten(admin_client):
    code1 = _create_pairing_code(admin_client)
    device_id = str(uuid.uuid4())
    first = APIClient().post(
        "/api/v1/devices/pair/",
        {"code": code1, "device_id": device_id, "name": "Original"},
        format="json",
    )
    assert first.status_code == 201
    original_token = first.json()["device_token"]

    code2 = _create_pairing_code(admin_client)
    second = APIClient().post(
        "/api/v1/devices/pair/",
        {"code": code2, "device_id": device_id, "name": "Hijack"},
        format="json",
    )
    assert second.status_code == 400
    assert DEVICE_EXISTS_ERROR in str(second.json())

    device = Device.objects.get(id=device_id)
    assert device.name == "Original"
    assert device.verify_token(original_token)
    # Second pairing code must remain unused so admin can retry with another UUID.
    unused = DevicePairingCode.objects.get(code_hash=hash_secret(code2))
    assert unused.used_at is None


@pytest.mark.django_db
def test_pair_throttle_exceeded(monkeypatch):
    from apps.devices.throttling import DevicePairBurstThrottle, DevicePairRateThrottle

    rates = {"device_pair": "100/hour", "device_pair_burst": "3/min"}
    monkeypatch.setattr(DevicePairBurstThrottle, "THROTTLE_RATES", rates)
    monkeypatch.setattr(DevicePairRateThrottle, "THROTTLE_RATES", rates)
    cache.clear()

    client = APIClient()
    statuses = []
    for _ in range(5):
        response = client.post(
            "/api/v1/devices/pair/",
            {
                "code": "AAAA-AAAA",
                "device_id": str(uuid.uuid4()),
                "name": "Throttle",
            },
            format="json",
        )
        statuses.append(response.status_code)

    assert 429 in statuses
    assert statuses.count(400) >= 1  # invalid code attempts before throttle


def test_compose_binds_db_redis_to_localhost_only():
    compose_path = _compose_file()
    data = yaml.safe_load(compose_path.read_text(encoding="utf-8"))

    db_ports = data["services"]["db"]["ports"]
    redis_ports = data["services"]["redis"]["ports"]
    web_ports = data["services"]["web"]["ports"]

    assert any(str(p).startswith("127.0.0.1:") for p in db_ports)
    assert any(str(p).startswith("127.0.0.1:") for p in redis_ports)
    assert not any(str(p).startswith("127.0.0.1:") for p in web_ports), (
        "Web API must remain reachable from LAN tablets"
    )
