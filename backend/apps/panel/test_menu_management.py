from unittest.mock import patch
from uuid import uuid4

import pytest
from django.test import Client, override_settings
from django.urls import reverse
from rest_framework.test import APIClient
from rest_framework_simplejwt.tokens import RefreshToken

from apps.accounts.models import Role, RoleCode, User
from apps.core.models import AuditLog
from apps.devices.models import Device, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation, KitchenTask
from apps.menu.models import MenuCategory, Product
from apps.orders.models import OrderItem

pytestmark = pytest.mark.django_db


@pytest.fixture(autouse=True)
def panel_urls(settings):
    settings.ROOT_URLCONF = "config.panel_urls"


@pytest.fixture
def administrator():
    return User.objects.create_user("menu-manager", role=Role.objects.get(code=RoleCode.ADMIN))


@pytest.fixture
def admin_client(client, administrator):
    client.force_login(administrator)
    return client


@pytest.fixture
def catalog():
    category = MenuCategory.objects.create(name="Салаты", sort_order=3)
    hot = KitchenStation.objects.get(code="HOT")
    cold = KitchenStation.objects.get(code="COLD")
    return category, hot, cold


def url(name, *args):
    return reverse(f"panel:menu_{name}", args=args)


def product_data(category, stations, **changes):
    return {
        "category": str(category.pk), "name": "Тёплый салат", "price": "120,45",
        "is_active": "on", "is_available": "on", "sort_order": 7,
        "kitchen_stations": [str(station.pk) for station in stations], **changes,
    }


def order_data(product):
    return {
        "operation_id": str(uuid4()), "id": str(uuid4()), "menu_version": product.version,
        "items": [{
            "id": str(uuid4()), "product_id": str(product.pk), "quantity": 1,
            "client_snapshot": {
                "product_name": product.name, "unit_price": product.price, "discount": 0,
                "kitchen_station_code": product.kitchen_station.code, "menu_version": product.version,
            },
        }],
    }


@pytest.mark.parametrize("role", [RoleCode.OPERATOR, RoleCode.KITCHEN])
def test_menu_access_requires_admin(client, role, catalog):
    category, hot, _ = catalog
    product = Product.objects.create(category=category, name="Блюдо", price=100, kitchen_station=hot)
    user = User.objects.create_user("other-role", role=Role.objects.get(code=role))
    routes = [
        url("categories"), url("products"), url("category_create"), url("product_create"),
        url("category_edit", category.pk), url("product_edit", product.pk),
    ]
    for route in routes:
        assert client.get(route).status_code == 302
    client.force_login(user)
    for route in routes:
        assert client.get(route).status_code == 403
    for route in routes[2:]:
        assert client.post(route).status_code == 403
    assert not AuditLog.objects.exists()


def test_categories_edit_filter_sort_and_deactivate(admin_client, administrator, catalog):
    old, hot, _ = catalog
    Product.objects.create(category=old, name="Блюдо", price=100, kitchen_station=hot)
    assert admin_client.post(url("category_create"), {
        "name": "Супы", "description": "Горячие", "sort_order": 2, "is_active": "on",
    }).url == url("categories")
    new = MenuCategory.objects.get(name="Супы")
    assert list(admin_client.get(url("categories")).context["page"]) == [new, old]
    edit = url("category_edit", old.pk)
    assert admin_client.get(edit, {"name": "Подмена"}).status_code == 200
    old.refresh_from_db()
    assert old.name == "Салаты" and old.sort_order == 3
    data = {"name": "Салаты дня", "description": "Сезонные", "sort_order": 1, "is_active": "on"}
    assert admin_client.post(edit, data).url == url("categories")
    page = admin_client.get(url("categories")).context["page"]
    assert list(page) == [old, new] and page[0].product_count == 1
    data.pop("is_active")
    assert admin_client.post(edit, data).status_code == 200
    assert admin_client.post(edit, {**data, "confirm": "1"}).url == url("categories")
    old.refresh_from_db()
    assert (old.is_active, old.name, old.sort_order, old.version) == (False, "Салаты дня", 1, 3)
    rows = admin_client.get(url("categories"), {"q": "дня", "activity": "inactive", "sort": "name"})
    assert list(rows.context["page"]) == [old]
    assert list(AuditLog.objects.filter(actor_user=administrator).order_by("created_at").values_list("action", flat=True)) == [
        "MENU_CATEGORY_CREATED", "MENU_CATEGORY_UPDATED", "MENU_CATEGORY_DEACTIVATED",
    ]


@pytest.mark.parametrize("price", ["-0.01", "oops", "0.001", "21474836.48", "NaN"])
def test_reject_invalid_prices(admin_client, catalog, price):
    category, hot, _ = catalog
    response = admin_client.post(url("product_create"), product_data(category, [hot], price=price))
    assert "price" in response.context["form"].errors
    assert not Product.objects.exists() and not AuditLog.objects.exists()


def test_product_filter_single_station_legacy_and_availability(admin_client, catalog):
    category, hot, cold = catalog
    data = product_data(category, [hot], price="21474836.47")
    assert admin_client.post(url("product_create"), data).url == url("products")
    product = Product.objects.get()
    assert (product.price, product.kitchen_station, product.station_codes()) == (2147483647, hot, [hot.code])
    product.kitchen_stations.clear()  # a pre-M2M/legacy-only product
    match = admin_client.get(url("products"), {
        "q": "салат", "station": hot.pk, "category": category.pk, "activity": "active",
        "availability": "yes", "sort": "price",
    })
    assert list(match.context["page"]) == [product]
    assert not list(admin_client.get(url("products"), {"station": cold.pk}).context["page"])
    edit = url("product_edit", product.pk)
    assert admin_client.get(edit, {"price": "0"}).context["form"]["kitchen_stations"].value() == [hot.pk]
    product.refresh_from_db()
    assert product.price == 2147483647
    data.pop("is_available")
    assert admin_client.post(edit, data).status_code == 200
    assert admin_client.post(edit, {**data, "confirm": "1"}).url == url("products")
    product.refresh_from_db()
    assert product.is_active and not product.is_available
    data.pop("is_active")
    assert admin_client.post(edit, {**data, "confirm": "1"}).url == url("products")
    assert admin_client.post(edit, {**data, "is_active": "on", "is_available": "on"}).url == url("products")
    assert set(AuditLog.objects.values_list("action", flat=True)) >= {
        "MENU_PRODUCT_CREATED", "MENU_PRODUCT_AVAILABILITY_CHANGED",
        "MENU_PRODUCT_DEACTIVATED", "MENU_PRODUCT_ACTIVATED",
    }


def test_inactive_station_rejected_and_old_assignment_can_be_repaired(admin_client, catalog):
    category, hot, cold = catalog
    product = Product.objects.create(category=category, name="Тёплый салат", price=100, kitchen_station=hot)
    KitchenStation.objects.filter(pk=hot.pk).update(is_active=False)
    response = admin_client.post(url("product_edit", product.pk), product_data(category, [hot]))
    assert "kitchen_stations" in response.context["form"].errors
    assert not AuditLog.objects.exists()
    assert admin_client.post(url("product_edit", product.pk), product_data(category, [cold])).url == url("products")
    product.refresh_from_db()
    assert product.kitchen_station == cold and product.station_codes() == [cold.code]


def test_order_snapshots_and_api_survive_menu_edit(admin_client, administrator, catalog):
    category, hot, cold = catalog
    data = product_data(category, [cold, hot])
    assert admin_client.post(url("product_create"), data).url == url("products")
    product = Product.objects.get()
    expected_stations = sorted([hot, cold], key=lambda station: (station.sort_order, station.code))
    assert product.price == 12045 and product.kitchen_station == expected_stations[0]
    assert product.station_codes() == [station.code for station in expected_stations]
    edit = url("product_edit", product.pk)
    assert admin_client.get(edit).context["form"]["kitchen_stations"].value() == [s.pk for s in expected_stations]

    role = Role.objects.get(code=RoleCode.OPERATOR)
    operator = User.objects.create_user("catalog-operator", role=role)
    device = Device.objects.create(
        name="Tablet", role=role, device_type=DeviceType.OPERATOR, auth_token_hash=hash_secret("fixture-token"),
    )
    api = APIClient()
    api.credentials(
        HTTP_AUTHORIZATION=f"Bearer {RefreshToken.for_user(operator).access_token}",
        HTTP_X_DEVICE_ID=str(device.pk), HTTP_X_DEVICE_TOKEN="fixture-token",
    )
    with override_settings(ROOT_URLCONF="config.urls"):
        row = api.get("/api/v1/menu/products/").json()[0]
        assert row["price"] == 12045 and row["kitchen_station_codes"] == product.station_codes()
        original_order = api.post("/api/v1/orders/", order_data(product), format="json")
    assert original_order.status_code == 201, original_order.content
    item = OrderItem.objects.get()
    old_tasks = list(KitchenTask.objects.filter(order_item=item).order_by("pk").values())

    updated = product_data(category, [cold], name="Салат новый", price="150.23", sort_order=4)
    assert admin_client.post(edit, updated).url == url("products")
    product.refresh_from_db()
    assert (product.price, product.version, product.kitchen_station) == (15023, 2, cold)
    with override_settings(ROOT_URLCONF="config.urls"):
        row = api.get("/api/v1/menu/").json()["categories"][0]["products"][0]
        assert (row["price"], row["version"], row["kitchen_station_codes"]) == (15023, 2, [cold.code])
        new_order = api.post("/api/v1/orders/", order_data(product), format="json")
    assert new_order.status_code == 201, new_order.content
    new_item = OrderItem.objects.exclude(pk=item.pk).get()
    assert (new_item.unit_price_snapshot, new_item.product_name_snapshot) == (15023, "Салат новый")
    assert list(new_item.kitchen_tasks.values_list("kitchen_station_snapshot_code", flat=True)) == [cold.code]

    updated.pop("is_available")
    assert admin_client.post(edit, {**updated, "confirm": "1"}).url == url("products")
    product.refresh_from_db()
    with override_settings(ROOT_URLCONF="config.urls"):
        assert api.get("/api/v1/menu/products/").json() == []
        assert api.post("/api/v1/orders/", order_data(product), format="json").status_code == 400
    item.refresh_from_db()
    assert (item.unit_price_snapshot, item.product_name_snapshot, item.menu_version_snapshot) == (12045, "Тёплый салат", 1)
    assert list(KitchenTask.objects.filter(order_item=item).order_by("pk").values()) == old_tasks
    event = AuditLog.objects.get(action="MENU_PRODUCT_UPDATED", entity_id=str(product.pk))
    assert event.actor_user == administrator
    assert (event.payload["old_price_kopecks"], event.payload["new_price_kopecks"]) == (12045, 15023)
    assert AuditLog.objects.filter(action="MENU_PRODUCT_STATIONS_CHANGED", entity_id=str(product.pk)).exists()


def test_csrf_and_audit_failure_roll_back_changes(admin_client, administrator, catalog):
    category, hot, cold = catalog
    product = Product.objects.create(category=category, name="Блюдо", price=100, kitchen_station=hot)
    csrf_client = Client(enforce_csrf_checks=True)
    csrf_client.force_login(administrator)
    for route in (url("category_create"), url("product_create"), url("category_edit", category.pk), url("product_edit", product.pk)):
        assert csrf_client.post(route).status_code == 403
    with patch("apps.panel.menu_views.record_action", side_effect=RuntimeError("audit failure")):
        with pytest.raises(RuntimeError, match="audit failure"):
            admin_client.post(url("product_edit", product.pk), product_data(category, [cold]))
    product.refresh_from_db()
    assert (product.price, product.version, product.kitchen_station) == (100, 1, hot)
    assert product.station_codes() == [hot.code] and not AuditLog.objects.exists()
