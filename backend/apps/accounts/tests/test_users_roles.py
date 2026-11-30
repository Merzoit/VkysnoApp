import pytest
from django.contrib.auth import get_user_model
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.core.permissions import IsAdminRole, IsOperatorRole

User = get_user_model()


@pytest.mark.django_db
def test_roles_seeded():
    codes = set(Role.objects.values_list("code", flat=True))
    assert codes >= {RoleCode.ADMIN, RoleCode.OPERATOR, RoleCode.KITCHEN}


@pytest.mark.django_db
def test_create_user_with_role():
    role = Role.objects.get(code=RoleCode.OPERATOR)
    user = User.objects.create_user(username="operator1", password="secure-pass-123", role=role)
    assert user.check_password("secure-pass-123")
    assert user.role_code == RoleCode.OPERATOR
    assert user.pk is not None


@pytest.mark.django_db
def test_login_returns_jwt_and_role():
    role = Role.objects.get(code=RoleCode.ADMIN)
    User.objects.create_user(username="admin1", password="secure-pass-123", role=role)
    client = APIClient()
    response = client.post(
        "/api/v1/auth/login/",
        {"username": "admin1", "password": "secure-pass-123"},
        format="json",
    )
    assert response.status_code == 200
    data = response.json()
    assert "access" in data
    assert "refresh" in data
    assert data["user"]["role"] == RoleCode.ADMIN


@pytest.mark.django_db
def test_permission_classes_by_role():
    admin = User.objects.create_user(
        username="a1",
        password="x",
        role=Role.objects.get(code=RoleCode.ADMIN),
    )
    kitchen = User.objects.create_user(
        username="k1",
        password="x",
        role=Role.objects.get(code=RoleCode.KITCHEN),
    )

    class DummyRequest:
        def __init__(self, user):
            self.user = user

    assert IsAdminRole().has_permission(DummyRequest(admin), None) is True
    assert IsAdminRole().has_permission(DummyRequest(kitchen), None) is False
    assert IsOperatorRole().has_permission(DummyRequest(admin), None) is True
