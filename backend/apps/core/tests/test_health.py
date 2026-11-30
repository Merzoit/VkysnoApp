import pytest
from django.urls import reverse


@pytest.mark.django_db
def test_health_endpoint_ok(client):
    response = client.get("/api/health/")
    assert response.status_code == 200
    payload = response.json()
    assert payload["status"] == "ok"
    assert payload["checks"]["database"] is True
    assert payload["checks"]["redis"] is True
    assert "password" not in str(payload).lower()
    assert "secret" not in str(payload).lower()


@pytest.mark.django_db
def test_health_url_resolves():
    assert reverse("health") == "/api/health/"
