from datetime import timedelta
from unittest.mock import patch

import pytest
from django.contrib.auth import get_user_model
from django.core.cache import cache
from django.db import OperationalError
from django.test import Client
from django.urls import reverse
from django.utils import timezone
from redis.exceptions import ConnectionError

from apps.accounts.models import Role, RoleCode
from apps.core.models import AuditLog
from apps.devices.models import Device, DeviceType

from .services.infrastructure import _check_database, _check_redis


@pytest.fixture
def panel_settings(settings):
    settings.ROOT_URLCONF = "config.panel_urls"


@pytest.fixture
def administrator():
    return get_user_model().objects.create_user(
        "panel-admin", "test-password", role=Role.objects.get(code=RoleCode.ADMIN),
    )


@pytest.mark.django_db
def test_login_logout_and_csrf(panel_settings, administrator):
    client = Client(enforce_csrf_checks=True)
    home, login, logout = (reverse(f"panel:{name}") for name in ("dashboard", "login", "logout"))
    assert client.get(home).url == f"{login}?next={home}"
    assert client.get(login).status_code == 200
    credentials = {"username": administrator.username, "password": "test-password"}
    assert client.post(login, credentials).status_code == 403
    assert client.post(login, credentials, HTTP_X_CSRFTOKEN=client.cookies["csrftoken"].value).url == home
    assert client.get(home).status_code == 200
    assert client.get(logout).status_code == 405
    assert client.post(logout).status_code == 403
    assert client.post(logout, HTTP_X_CSRFTOKEN=client.cookies["csrftoken"].value).url == login
    assert client.get(home).status_code == 302


@pytest.mark.django_db
@pytest.mark.parametrize("role", [RoleCode.OPERATOR, RoleCode.KITCHEN])
def test_non_admin_cannot_log_in_or_open_dashboard(panel_settings, client, role):
    user = get_user_model().objects.create_user(
        f"panel-{role}", "test-password", role=Role.objects.get(code=role),
    )
    assert client.post("/login/", {"username": user.username, "password": "test-password"}).status_code == 200
    assert client.get("/").status_code == 302
    client.force_login(user)
    assert client.get("/").status_code == 403
    assert client.post("/logout/").status_code == 403


@pytest.mark.django_db
def test_login_throttle(panel_settings, client, administrator):
    username = administrator.username
    from .login_throttle import _key

    cache.delete(_key(username, "127.0.0.1"))
    try:
        for _ in range(5):
            assert client.post("/login/", {"username": username, "password": "wrong"}).status_code == 200
        response = client.post("/login/", {"username": username, "password": "test-password"})
        assert "Слишком много попыток" in response.content.decode()
    finally:
        cache.delete(_key(username, "127.0.0.1"))


@pytest.mark.django_db
def test_postgresql_health():
    assert _check_database().ok
    with patch("apps.panel.services.infrastructure.connection.ensure_connection", side_effect=OperationalError):
        assert not _check_database().ok


def test_redis_health():
    with patch("redis.from_url") as from_url:
        client = from_url.return_value
        client.ping.return_value = True
        assert _check_redis().ok
        client.ping.assert_called_once()
        client.ping.side_effect = ConnectionError
        assert not _check_redis().ok


@pytest.mark.django_db
def test_dashboard_displays_real_data_during_redis_failure(panel_settings, client, administrator):
    role = Role.objects.get(code=RoleCode.OPERATOR)
    now = timezone.now()
    for name, last_seen, active in (
        ("Online", now, True), ("Old", now - timedelta(minutes=31), True),
        ("New", None, True), ("Disabled", now, False),
    ):
        Device.objects.create(
            name=name, role=role, device_type=DeviceType.OPERATOR,
            last_seen_at=last_seen, is_active=active,
        )
    AuditLog.objects.create(
        action="PAYMENT_CONFIRMED", entity_type="order", payload={"token": "private-test-value"},
    )
    client.force_login(administrator)
    with patch("redis.from_url", side_effect=ConnectionError("private-test-value")):
        response = client.get("/")
    assert response.status_code == 200
    assert response.context["health"].database.ok
    assert not response.context["health"].redis.ok
    counts = response.context["devices"]
    assert (counts.total, counts.online, counts.never_seen) == (4, 1, 1)
    body = response.content.decode()
    assert "PAYMENT_CONFIRMED" in body
    assert "private-test-value" not in body


@pytest.mark.django_db
def test_listener_routes_are_disjoint(client, settings, administrator):
    assert client.get("/panel/").status_code == 404
    assert client.get("/api/health/").status_code == 200
    settings.ROOT_URLCONF = "config.panel_urls"
    client.force_login(administrator)
    for path in ("/api/health/", "/api/v1/menu/", "/admin/", "/database/", "/devices/", "/menu/"):
        assert client.get(path).status_code == 404
