from __future__ import annotations

import pytest
from django.contrib.auth import get_user_model
from django.core.exceptions import ValidationError
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.devices.models import Device, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation
from apps.menu.models import MenuCategory, Product

User = get_user_model()


@pytest.fixture
def stations(db):
    return {
        "HOT": KitchenStation.objects.get(code="HOT"),
        "COLD": KitchenStation.objects.get(code="COLD"),
        "GRILL": KitchenStation.objects.get(code="GRILL"),
    }


@pytest.fixture
def operator_client(db):
    user = User.objects.create_user(
        username="menu-op",
        password="secure-pass-123",
        role=Role.objects.get(code=RoleCode.OPERATOR),
    )
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": "menu-op", "password": "secure-pass-123"},
        format="json",
    )
    client.credentials(HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}")
    return client


@pytest.fixture
def device_client(db):
    device = Device.objects.create(
        name="Operator tablet",
        device_type=DeviceType.OPERATOR,
        role=Role.objects.get(code=RoleCode.OPERATOR),
        auth_token_hash=hash_secret("device-token-menu"),
    )
    client = APIClient()
    client.credentials(
        HTTP_X_DEVICE_ID=str(device.id),
        HTTP_X_DEVICE_TOKEN="device-token-menu",
    )
    return client


@pytest.mark.django_db
def test_create_category():
    category = MenuCategory.objects.create(name="Soups", sort_order=1)
    assert category.id is not None
    assert category.is_active is True


@pytest.mark.django_db
def test_create_product_with_relations(stations):
    category = MenuCategory.objects.create(name="Mains", sort_order=1)
    product = Product.objects.create(
        category=category,
        name="Steak",
        price=159900,
        kitchen_station=stations["GRILL"],
        sort_order=2,
    )
    assert product.category_id == category.id
    assert product.kitchen_station.code == "GRILL"
    assert product.price_display == "1599.00"


@pytest.mark.django_db
def test_negative_price_rejected(stations):
    category = MenuCategory.objects.create(name="Drinks")
    product = Product(
        category=category,
        name="Bad",
        price=-1,
        kitchen_station=stations["COLD"],
    )
    with pytest.raises(ValidationError):
        product.full_clean()


@pytest.mark.django_db
def test_category_and_product_ordering(stations):
    c2 = MenuCategory.objects.create(name="B", sort_order=2)
    c1 = MenuCategory.objects.create(name="A", sort_order=1)
    Product.objects.create(
        category=c1, name="Second", price=100, kitchen_station=stations["HOT"], sort_order=2
    )
    Product.objects.create(
        category=c1, name="First", price=100, kitchen_station=stations["HOT"], sort_order=1
    )

    categories = list(MenuCategory.objects.all())
    assert [c.name for c in categories] == ["A", "B"]
    products = list(Product.objects.filter(category=c1))
    assert [p.name for p in products] == ["First", "Second"]
    assert c2.name == "B"


@pytest.mark.django_db
def test_menu_api_hides_inactive_and_unavailable(operator_client, stations):
    active = MenuCategory.objects.create(name="Active", sort_order=1, is_active=True)
    MenuCategory.objects.create(name="Hidden", sort_order=2, is_active=False)

    Product.objects.create(
        category=active,
        name="Visible",
        price=5000,
        kitchen_station=stations["HOT"],
        is_active=True,
        is_available=True,
        sort_order=1,
    )
    Product.objects.create(
        category=active,
        name="Inactive",
        price=5000,
        kitchen_station=stations["HOT"],
        is_active=False,
        is_available=True,
        sort_order=2,
    )
    Product.objects.create(
        category=active,
        name="Unavailable",
        price=5000,
        kitchen_station=stations["HOT"],
        is_active=True,
        is_available=False,
        sort_order=3,
    )

    response = operator_client.get("/api/v1/menu/")
    assert response.status_code == 200
    payload = response.json()
    assert "categories" in payload
    names = [c["name"] for c in payload["categories"]]
    assert names == ["Active"]
    product_names = [p["name"] for p in payload["categories"][0]["products"]]
    assert product_names == ["Visible"]


@pytest.mark.django_db
def test_products_filter_by_category(operator_client, stations):
    cat_a = MenuCategory.objects.create(name="A", sort_order=1)
    cat_b = MenuCategory.objects.create(name="B", sort_order=2)
    Product.objects.create(
        category=cat_a, name="A1", price=100, kitchen_station=stations["HOT"], sort_order=1
    )
    Product.objects.create(
        category=cat_b, name="B1", price=100, kitchen_station=stations["COLD"], sort_order=1
    )

    response = operator_client.get(f"/api/v1/menu/products/?category={cat_a.id}")
    assert response.status_code == 200
    data = response.json()
    items = data["results"] if isinstance(data, dict) and "results" in data else data
    assert [p["name"] for p in items] == ["A1"]


def _product_list_names(response) -> list[str]:
    data = response.json()
    items = data["results"] if isinstance(data, dict) and "results" in data else data
    return [p["name"] for p in items]


@pytest.mark.django_db
def test_products_list_excludes_inactive_category(operator_client, stations):
    active = MenuCategory.objects.create(name="Active Cat", sort_order=1, is_active=True)
    inactive = MenuCategory.objects.create(name="Inactive Cat", sort_order=2, is_active=False)
    Product.objects.create(
        category=active,
        name="From Active",
        price=100,
        kitchen_station=stations["HOT"],
        is_active=True,
        is_available=True,
        sort_order=1,
    )
    Product.objects.create(
        category=inactive,
        name="From Inactive",
        price=100,
        kitchen_station=stations["COLD"],
        is_active=True,
        is_available=True,
        sort_order=1,
    )

    response = operator_client.get("/api/v1/menu/products/")
    assert response.status_code == 200
    assert _product_list_names(response) == ["From Active"]


@pytest.mark.django_db
def test_products_filter_inactive_category_returns_empty(operator_client, stations):
    inactive = MenuCategory.objects.create(name="Hidden Cat", sort_order=1, is_active=False)
    Product.objects.create(
        category=inactive,
        name="Hidden Dish",
        price=200,
        kitchen_station=stations["GRILL"],
        is_active=True,
        is_available=True,
        sort_order=1,
    )

    response = operator_client.get(f"/api/v1/menu/products/?category={inactive.id}")
    assert response.status_code == 200
    assert _product_list_names(response) == []


@pytest.mark.django_db
def test_menu_requires_auth(stations):
    MenuCategory.objects.create(name="X")
    anon = APIClient()
    assert anon.get("/api/v1/menu/").status_code in (401, 403)


@pytest.mark.django_db
def test_menu_accessible_with_device_token(device_client, stations):
    cat = MenuCategory.objects.create(name="Device Cat", sort_order=1)
    Product.objects.create(
        category=cat,
        name="Device Dish",
        price=2500,
        kitchen_station=stations["GRILL"],
        sort_order=1,
    )
    response = device_client.get("/api/v1/menu/")
    assert response.status_code == 200
    assert response.json()["categories"][0]["products"][0]["price"] == 2500
    assert response.json()["categories"][0]["products"][0]["kitchen_station_code"] == "GRILL"


@pytest.mark.django_db
def test_menu_json_structure(operator_client, stations):
    cat = MenuCategory.objects.create(name="Salads", description="Fresh", sort_order=1)
    Product.objects.create(
        category=cat,
        name="Caesar",
        description="Classic",
        price=45000,
        kitchen_station=stations["COLD"],
        sort_order=1,
        prep_time_minutes=10,
    )
    response = operator_client.get("/api/v1/menu/")
    assert response.status_code == 200
    category = response.json()["categories"][0]
    assert set(category.keys()) >= {
        "id",
        "name",
        "description",
        "sort_order",
        "is_active",
        "products",
    }
    product = category["products"][0]
    assert set(product.keys()) >= {
        "id",
        "name",
        "price",
        "kitchen_station_code",
        "sort_order",
        "is_active",
        "is_available",
    }
    assert isinstance(product["price"], int)


@pytest.mark.django_db
def test_active_categories_endpoint(operator_client):
    MenuCategory.objects.create(name="On", is_active=True, sort_order=1)
    MenuCategory.objects.create(name="Off", is_active=False, sort_order=2)
    response = operator_client.get("/api/v1/menu/categories/")
    assert response.status_code == 200
    data = response.json()
    items = data["results"] if isinstance(data, dict) and "results" in data else data
    assert [c["name"] for c in items] == ["On"]
