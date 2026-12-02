import uuid

import pytest
from django.contrib.auth import get_user_model
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.devices.models import Device, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation

User = get_user_model()


@pytest.fixture(autouse=True)
def isolate_pairing_limits(settings):
    settings.CACHES = {
        **settings.CACHES,
        "default": {
            "BACKEND": "django.core.cache.backends.locmem.LocMemCache",
            "LOCATION": str(uuid.uuid4()),
        },
    }


@pytest.fixture
def admin_client(db):
    user = User.objects.create_user(
        username="admin",
        password="secure-pass-123",
        role=Role.objects.get(code=RoleCode.ADMIN),
        is_staff=True,
    )
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": "admin", "password": "secure-pass-123"},
        format="json",
    )
    client.credentials(HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}")
    client.user = user
    return client


@pytest.mark.django_db
def test_stations_seeded():
    codes = set(KitchenStation.objects.values_list("code", flat=True))
    assert codes >= {"HOT", "COLD", "GRILL"}


@pytest.mark.django_db
def test_device_model_token_hash_not_plaintext():
    device = Device.objects.create(
        name="Operator 1",
        device_type=DeviceType.OPERATOR,
        role=Role.objects.get(code=RoleCode.OPERATOR),
        auth_token_hash=hash_secret("plain-token"),
    )
    assert device.auth_token_hash != "plain-token"
    assert device.verify_token("plain-token")
    assert not device.verify_token("wrong")


@pytest.mark.django_db
def test_pair_requires_valid_code(admin_client):
    # Without pairing code
    response = APIClient().post(
        "/api/v1/devices/pair/",
        {
            "code": "ZZZZ-ZZZZ",
            "device_id": str(uuid.uuid4()),
            "name": "Tablet",
        },
        format="json",
    )
    assert response.status_code == 400

    create = admin_client.post(
        "/api/v1/devices/pairing-codes/",
        {"device_type": "KITCHEN", "kitchen_station_code": "HOT", "ttl_minutes": 15},
        format="json",
    )
    assert create.status_code == 201
    code = create.json()["code"]
    device_id = str(uuid.uuid4())

    pair = APIClient().post(
        "/api/v1/devices/pair/",
        {
            "code": code,
            "device_id": device_id,
            "name": "Hot Kitchen",
            "app_version": "0.1.0",
        },
        format="json",
    )
    assert pair.status_code == 201
    body = pair.json()
    assert "device_token" in body
    assert body["device"]["kitchen_station_code"] == "HOT"

    # Code is single-use
    again = APIClient().post(
        "/api/v1/devices/pair/",
        {"code": code, "device_id": str(uuid.uuid4()), "name": "Other"},
        format="json",
    )
    assert again.status_code == 400


@pytest.mark.django_db
def test_revoke_device(admin_client):
    create = admin_client.post(
        "/api/v1/devices/pairing-codes/",
        {"device_type": "OPERATOR", "ttl_minutes": 10},
        format="json",
    )
    pair = APIClient().post(
        "/api/v1/devices/pair/",
        {
            "code": create.json()["code"],
            "device_id": str(uuid.uuid4()),
            "name": "Operator tablet",
        },
        format="json",
    )
    device_id = pair.json()["device"]["id"]
    token = pair.json()["device_token"]

    hb = APIClient().post(
        "/api/v1/devices/heartbeat/",
        {"app_version": "0.1.0"},
        format="json",
        HTTP_X_DEVICE_ID=device_id,
        HTTP_X_DEVICE_TOKEN=token,
    )
    assert hb.status_code == 200

    revoke = admin_client.post(f"/api/v1/devices/{device_id}/revoke/")
    assert revoke.status_code == 200

    hb2 = APIClient().post(
        "/api/v1/devices/heartbeat/",
        {},
        format="json",
        HTTP_X_DEVICE_ID=device_id,
        HTTP_X_DEVICE_TOKEN=token,
    )
    assert hb2.status_code in (401, 403)


@pytest.mark.django_db
def test_kitchen_pairing_requires_station(admin_client):
    response = admin_client.post(
        "/api/v1/devices/pairing-codes/",
        {"device_type": "KITCHEN", "ttl_minutes": 10},
        format="json",
    )
    assert response.status_code == 400
