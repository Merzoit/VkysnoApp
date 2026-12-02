from datetime import timedelta
from uuid import uuid4

import pytest
from django.test import Client, override_settings
from django.urls import reverse
from django.utils import timezone
from rest_framework_simplejwt.tokens import RefreshToken

from apps.accounts.models import Role, RoleCode, User
from apps.core.models import AuditLog
from apps.devices.models import Device, DevicePairingCode, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation

pytestmark = pytest.mark.django_db
PASSWORD = "Example.test-password-74"
NEW_PASSWORD = "Another.test-password-95"
TOKEN = "fixture-device-token"


@pytest.fixture(autouse=True)
def panel_urls(settings):
    settings.ROOT_URLCONF = "config.panel_urls"


@pytest.fixture
def operator_role():
    return Role.objects.get(code=RoleCode.OPERATOR)


@pytest.fixture
def administrator():
    return User.objects.create_user("manager", PASSWORD, role=Role.objects.get(code=RoleCode.ADMIN))


@pytest.fixture
def admin_client(client, administrator):
    client.force_login(administrator)
    return client


@pytest.fixture
def device(operator_role):
    return Device.objects.create(
        name="Tablet 24", role=operator_role, device_type=DeviceType.OPERATOR,
        last_seen_at=timezone.now(), auth_token_hash=hash_secret(TOKEN), meta={"key": TOKEN},
    )


def url(name, *args):
    return reverse(f"panel:{name}", args=args)


def pairing_data(**fields):
    return {"device_type": DeviceType.OPERATOR, "ttl_minutes": 30, "request_id": uuid4(), **fields}


def employee_data(employee_role, **fields):
    return {
        "username": "new-employee", "role": employee_role.pk, "first_name": "Иван", "last_name": "Петров",
        "email": "testing@example.com", "password1": PASSWORD, "password2": PASSWORD, **fields,
    }


@pytest.mark.parametrize("role", [RoleCode.OPERATOR, RoleCode.KITCHEN])
def test_management_access_requires_admin(client, role, device):
    actor = User.objects.create_user("non-admin", PASSWORD, role=Role.objects.get(code=role))
    get_routes = [
        url("devices"), url("device", device.pk), url("pairing_codes"), url("pairing_create"),
        url("employees"), url("employee_create"), url("employee_edit", actor.pk),
        url("employee_password", actor.pk),
    ]
    post_routes = [
        url("device_action", device.pk, "revoke"), url("pairing_revoke", uuid4()),
        url("pairing_create"), url("employee_create"), url("employee_edit", actor.pk),
        url("employee_password", actor.pk),
    ]
    for route in get_routes:
        assert client.get(route).status_code == 302
    client.force_login(actor)
    for route in get_routes:
        assert client.get(route).status_code == 403
    for route in post_routes:
        assert client.post(route).status_code == 403
    assert not AuditLog.objects.exists()


def test_devices_filter_and_details(admin_client, device):
    Device.objects.create(
        name="Older tablet", role=device.role, device_type=DeviceType.OPERATOR,
        last_seen_at=timezone.now() - timedelta(minutes=31),
    )
    response = admin_client.get(url("devices"), {"q": device.pk, "connection": "online"})
    assert response.status_code == 200
    assert list(response.context["page"]) == [device]
    assert "На связи" in response.content.decode()
    assert list(admin_client.get(url("devices"), {"connection": "offline"}).context["page"])[0].name == "Older tablet"
    response = admin_client.get(url("device", device.pk))
    assert response.status_code == 200
    assert TOKEN not in response.content.decode()
    assert device.auth_token_hash not in response.content.decode()


@pytest.mark.parametrize("action,event", [
    ("deactivate", "DEVICE_DEACTIVATED"), ("revoke", "DEVICE_TOKEN_REVOKED"),
])
def test_device_revocation_is_irreversible(admin_client, administrator, device, action, event):
    route = url("device_action", device.pk, action)
    headers = {"HTTP_X_DEVICE_ID": str(device.pk), "HTTP_X_DEVICE_TOKEN": TOKEN}
    with override_settings(ROOT_URLCONF="config.urls"):
        assert Client().post("/api/v1/devices/heartbeat/", {}, content_type="application/json", **headers).status_code == 200
    assert admin_client.get(route).status_code == 405
    device.refresh_from_db()
    assert device.is_active and device.token_revoked_at is None
    assert admin_client.post(route).status_code == 302
    device.refresh_from_db()
    revoked_at = device.token_revoked_at
    assert revoked_at and not device.is_active
    with override_settings(ROOT_URLCONF="config.urls"):
        assert Client().post("/api/v1/devices/heartbeat/", {}, content_type="application/json", **headers).status_code in (401, 403)
    admin_client.post(route)
    admin_client.post(url("device_action", device.pk, "reactivate"))
    device.refresh_from_db()
    assert device.token_revoked_at == revoked_at and not device.is_active
    assert list(AuditLog.objects.values_list("action", "actor_user", "device")) == [
        (event, administrator.pk, device.pk),
    ]
    assert event in admin_client.get(url("device", device.pk)).content.decode()


def test_reactivate_device_without_revocation(admin_client, device):
    Device.objects.filter(pk=device.pk).update(is_active=False)
    assert admin_client.post(url("device_action", device.pk, "reactivate")).status_code == 302
    device.refresh_from_db()
    assert device.verify_token(TOKEN)
    assert AuditLog.objects.get().action == "DEVICE_REACTIVATED"


def test_pairing_code_has_one_time_display_and_can_be_revoked(admin_client, administrator):
    create_url = url("pairing_create")
    data = pairing_data()
    response = admin_client.post(create_url, data)
    assert response.status_code == 200
    assert "no-store" in response["Cache-Control"]
    code = response.context["code"]
    pairing = DevicePairingCode.objects.get()
    assert pairing.code_hash == hash_secret(code)
    assert pairing.role.code == RoleCode.OPERATOR
    assert pairing.kitchen_station is None
    assert admin_client.post(create_url, data).status_code == 302
    for route in (create_url, url("pairing_codes")):
        body = admin_client.get(route).content.decode()
        assert code not in body and pairing.code_hash not in body
    revoke = url("pairing_revoke", pairing.pk)
    assert admin_client.get(revoke).status_code == 405
    assert admin_client.post(revoke).status_code == 302
    assert admin_client.post(revoke).status_code == 302
    pairing.refresh_from_db()
    assert not pairing.is_usable and pairing.is_revoked
    with override_settings(ROOT_URLCONF="config.urls"):
        assert Client().post("/api/v1/devices/pair/", {
            "code": code, "device_id": str(uuid4()), "name": "Blocked tablet",
        }, content_type="application/json").status_code == 400
    events = AuditLog.objects.filter(actor_user=administrator).order_by("created_at")
    assert list(events.values_list("action", flat=True)) == ["PAIRING_CODE_CREATED", "PAIRING_CODE_REVOKED"]
    assert all(code not in str(event.payload) and pairing.code_hash not in str(event.payload) for event in events)


def test_kitchen_pairing_requires_station_and_used_or_expired_codes_stay_unchanged(admin_client):
    create_url = url("pairing_create")
    data = pairing_data(device_type=DeviceType.KITCHEN)
    response = admin_client.post(create_url, data)
    assert "kitchen_station" in response.context["form"].errors
    assert not AuditLog.objects.exists()
    station = KitchenStation.objects.get(code="HOT")
    response = admin_client.post(create_url, {**data, "kitchen_station": station.pk})
    assert response.context["code"]
    pairing = DevicePairingCode.objects.get()
    assert pairing.kitchen_station == station and pairing.role.code == RoleCode.KITCHEN
    for field in ("used_at", "expires_at"):
        DevicePairingCode.objects.filter(pk=pairing.pk).update(**{field: timezone.now() - timedelta(seconds=1)})
        assert admin_client.post(url("pairing_revoke", pairing.pk)).status_code == 302
        pairing.refresh_from_db()
        assert not pairing.is_revoked
        if field == "used_at":
            DevicePairingCode.objects.filter(pk=pairing.pk).update(used_at=None)
    assert AuditLog.objects.count() == 1


def test_employee_creation_validation_and_search(admin_client, operator_role):
    create = url("employee_create")
    for changes, invalid_field in (
        ({"password1": "123", "password2": "123"}, "password2"), ({"role": uuid4()}, "role"),
    ):
        response = admin_client.post(create, employee_data(operator_role, **changes))
        assert invalid_field in response.context["form"].errors
        assert not AuditLog.objects.exists()
    assert admin_client.post(create, employee_data(operator_role)).status_code == 302
    employee = User.objects.get(username="new-employee")
    assert employee.role == operator_role and employee.check_password(PASSWORD)
    assert employee.password != PASSWORD and not employee.is_staff
    assert admin_client.post(create, employee_data(operator_role)).status_code == 200
    for query in ("Иван Петров", "testing@example.com", "employee"):
        response = admin_client.get(url("employees"), {"q": query, "role": RoleCode.OPERATOR})
        assert list(response.context["page"]) == [employee]
        assert PASSWORD not in response.content.decode() and employee.password not in response.content.decode()
    event = AuditLog.objects.get()
    assert event.action == "EMPLOYEE_CREATED" and not event.payload


def test_employee_block_password_and_existing_jwt(admin_client, operator_role):
    employee = User.objects.create_user("operator", PASSWORD, role=operator_role)
    refresh = RefreshToken.for_user(employee)
    bearer = {"HTTP_AUTHORIZATION": f"Bearer {refresh.access_token}"}
    with override_settings(ROOT_URLCONF="config.urls"):
        assert Client().get("/api/v1/devices/", **bearer).status_code == 200
    edit = url("employee_edit", employee.pk)
    assert admin_client.get(edit, {"is_active": ""}).status_code == 200
    employee.refresh_from_db()
    assert employee.is_active
    assert admin_client.post(edit, {"role": operator_role.pk}).status_code == 302
    employee.refresh_from_db()
    assert not employee.is_active
    assert not Client().login(username=employee.username, password=PASSWORD)
    with override_settings(ROOT_URLCONF="config.urls"):
        assert Client().get("/api/v1/devices/", **bearer).status_code in (401, 403)
        response = Client().post("/api/v1/auth/refresh/", {"refresh": str(refresh)}, content_type="application/json")
        assert response.status_code in (401, 403)
    assert admin_client.post(edit, {"role": operator_role.pk, "is_active": "on"}).status_code == 302
    assert admin_client.post(edit, {
        "role": operator_role.pk, "is_active": "on", "first_name": "Иван",
    }).status_code == 302
    password_url = url("employee_password", employee.pk)
    password_data = {"new_password1": NEW_PASSWORD, "new_password2": NEW_PASSWORD}
    assert admin_client.post(password_url, password_data).status_code == 302
    assert admin_client.post(password_url, password_data).status_code == 200
    employee.refresh_from_db()
    assert employee.check_password(NEW_PASSWORD)
    events = AuditLog.objects.order_by("created_at")
    assert list(events.values_list("action", flat=True)) == [
        "EMPLOYEE_DEACTIVATED", "EMPLOYEE_REACTIVATED", "EMPLOYEE_UPDATED", "EMPLOYEE_PASSWORD_CHANGED",
    ]
    assert all(NEW_PASSWORD not in str(event.payload) and employee.password not in str(event.payload) for event in events)


def test_last_active_admin_is_protected(admin_client, administrator, operator_role):
    second = User.objects.create_user("backup-manager", PASSWORD, role=administrator.role)
    assert admin_client.post(url("employee_edit", second.pk), {"role": second.role_id}).status_code == 302
    for data in ({"role": administrator.role_id}, {"role": operator_role.pk, "is_active": "on"}):
        response = admin_client.post(url("employee_edit", administrator.pk), data)
        assert "активный администратор" in response.content.decode()
    administrator.refresh_from_db()
    assert administrator.is_active and administrator.role_code == RoleCode.ADMIN
    assert list(AuditLog.objects.values_list("action", flat=True)) == ["EMPLOYEE_DEACTIVATED"]


def test_panel_admin_cannot_take_over_django_superuser(admin_client):
    privileged = User.objects.create_superuser("django-root", password=PASSWORD)
    assert admin_client.get(url("employee_edit", privileged.pk)).status_code == 403
    assert admin_client.post(url("employee_password", privileged.pk), {}).status_code == 403


def test_management_posts_require_csrf(administrator, device):
    csrf_client = Client(enforce_csrf_checks=True)
    csrf_client.force_login(administrator)
    for route in (
        url("device_action", device.pk, "revoke"), url("pairing_create"), url("pairing_revoke", uuid4()),
        url("employee_create"), url("employee_edit", administrator.pk), url("employee_password", administrator.pk),
    ):
        assert csrf_client.post(route).status_code == 403
    assert not AuditLog.objects.exists()
