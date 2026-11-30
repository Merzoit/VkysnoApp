import uuid

import pytest
from django.contrib.admin.sites import AdminSite
from django.contrib.auth import get_user_model
from django.contrib.messages.storage.fallback import FallbackStorage
from django.core.cache import cache
from django.test import RequestFactory
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.devices.admin import DevicePairingCodeAdmin, DevicePairingCodeAdminForm
from apps.devices.models import DevicePairingCode, DeviceType, hash_secret
from apps.devices.services.pairing import create_pairing_code
from apps.kitchen.models import KitchenStation

User = get_user_model()


@pytest.fixture(autouse=True)
def clear_throttle_cache():
    cache.clear()
    yield
    cache.clear()


@pytest.fixture
def admin_user(db):
    return User.objects.create_user(
        username="pairing-admin",
        password="secure-pass-123",
        role=Role.objects.get(code=RoleCode.ADMIN),
        is_staff=True,
        is_superuser=True,
    )


@pytest.fixture
def admin_request(admin_user):
    factory = RequestFactory()
    request = factory.post("/admin/devices/devicepairingcode/add/")
    request.user = admin_user
    setattr(request, "session", "session")
    messages = FallbackStorage(request)
    setattr(request, "_messages", messages)
    return request


@pytest.mark.django_db
def test_admin_create_pairing_code_generates_nonempty_unique_hash(admin_request):
    admin = DevicePairingCodeAdmin(DevicePairingCode, AdminSite())
    form = DevicePairingCodeAdminForm(
        data={
            "device_type": DeviceType.OPERATOR,
            "kitchen_station": "",
            "name_hint": "front",
            "ttl_minutes": 30,
        }
    )
    assert form.is_valid(), form.errors
    obj = DevicePairingCode()
    admin.save_model(admin_request, obj, form, change=False)

    pairing = DevicePairingCode.objects.get(pk=obj.pk)
    assert pairing.code_hash
    assert len(pairing.code_hash) == 64
    assert pairing.created_by_id == admin_request.user.id
    assert pairing.role.code == RoleCode.OPERATOR
    assert pairing.kitchen_station_id is None

    # Plaintext appears once in the success message.
    stored = list(admin_request._messages)
    assert len(stored) == 1
    message = str(stored[0])
    assert "Show this code" in message
    # Extract AB12-CD34-like token from message.
    code = next(part.strip(".,") for part in message.split() if "-" in part and len(part) >= 9)
    assert pairing.code_hash == hash_secret(code)

    # Re-open change form: plaintext must not be in model representation / fields.
    assert not hasattr(pairing, "_raw_code")
    assert code not in repr(pairing)
    assert pairing.code_hash != code


@pytest.mark.django_db
def test_admin_second_create_does_not_collide_on_empty_hash(admin_request):
    admin = DevicePairingCodeAdmin(DevicePairingCode, AdminSite())
    for hint in ("a", "b"):
        form = DevicePairingCodeAdminForm(
            data={
                "device_type": DeviceType.OPERATOR,
                "kitchen_station": "",
                "name_hint": hint,
                "ttl_minutes": 15,
            }
        )
        assert form.is_valid(), form.errors
        obj = DevicePairingCode()
        admin.save_model(admin_request, obj, form, change=False)

    hashes = list(DevicePairingCode.objects.values_list("code_hash", flat=True))
    assert len(hashes) == 2
    assert all(h for h in hashes)
    assert hashes[0] != hashes[1]
    assert "" not in hashes


@pytest.mark.django_db
def test_admin_kitchen_requires_active_station(admin_request):
    form = DevicePairingCodeAdminForm(
        data={
            "device_type": DeviceType.KITCHEN,
            "kitchen_station": "",
            "name_hint": "",
            "ttl_minutes": 30,
        }
    )
    assert not form.is_valid()
    assert "kitchen_station" in form.errors

    station = KitchenStation.objects.get(code="HOT")
    form_ok = DevicePairingCodeAdminForm(
        data={
            "device_type": DeviceType.KITCHEN,
            "kitchen_station": str(station.pk),
            "name_hint": "",
            "ttl_minutes": 30,
        }
    )
    assert form_ok.is_valid(), form_ok.errors
    admin = DevicePairingCodeAdmin(DevicePairingCode, AdminSite())
    obj = DevicePairingCode()
    admin.save_model(admin_request, obj, form_ok, change=False)
    pairing = DevicePairingCode.objects.get(pk=obj.pk)
    assert pairing.kitchen_station_id == station.id
    assert pairing.role.code == RoleCode.KITCHEN


@pytest.mark.django_db
def test_admin_created_code_can_pair_and_cannot_reuse(admin_user):
    result = create_pairing_code(
        device_type=DeviceType.OPERATOR,
        created_by=admin_user,
        ttl_minutes=30,
    )
    plaintext = result.raw_code
    device_id = str(uuid.uuid4())
    client = APIClient()
    pair = client.post(
        "/api/v1/devices/pair/",
        {"code": plaintext, "device_id": device_id, "name": "Op Tab"},
        format="json",
    )
    assert pair.status_code == 201

    reuse = client.post(
        "/api/v1/devices/pair/",
        {"code": plaintext, "device_id": str(uuid.uuid4()), "name": "Other"},
        format="json",
    )
    assert reuse.status_code == 400


@pytest.mark.django_db
def test_admin_expired_code_rejected(admin_user):
    from django.utils import timezone
    from datetime import timedelta

    result = create_pairing_code(
        device_type=DeviceType.OPERATOR,
        created_by=admin_user,
        ttl_minutes=30,
    )
    pairing = result.pairing
    pairing.expires_at = timezone.now() - timedelta(minutes=1)
    pairing.save(update_fields=["expires_at"])

    client = APIClient()
    resp = client.post(
        "/api/v1/devices/pair/",
        {
            "code": result.raw_code,
            "device_id": str(uuid.uuid4()),
            "name": "Late",
        },
        format="json",
    )
    assert resp.status_code == 400


@pytest.mark.django_db
def test_api_pairing_codes_still_works(admin_user):
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": "pairing-admin", "password": "secure-pass-123"},
        format="json",
    )
    client.credentials(HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}")
    create = client.post(
        "/api/v1/devices/pairing-codes/",
        {"device_type": "OPERATOR", "ttl_minutes": 10},
        format="json",
    )
    assert create.status_code == 201
    body = create.json()
    assert body["code"]
    pairing = DevicePairingCode.objects.get(id=body["id"])
    assert pairing.code_hash == hash_secret(body["code"])
    assert pairing.code_hash != body["code"]
