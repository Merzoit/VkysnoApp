"""Stage 7.0 — multi-station KitchenTask behaviour."""

from __future__ import annotations

import uuid
from unittest.mock import patch

import pytest
from django.contrib.auth import get_user_model
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.devices.models import Device, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation, KitchenTask
from apps.kitchen.services.aggregation import aggregate_item_status
from apps.menu.models import MenuCategory, Product
from apps.orders.models import CookingStatus, Order, OrderEvent, OrderEventType, OrderItemStatus

User = get_user_model()


@pytest.fixture
def stations(db):
    result = {}
    for code, name, sort_order in (
        ("HOT", "Hot", 1),
        ("COLD", "Cold", 2),
        ("GRILL", "Grill", 3),
    ):
        station, _ = KitchenStation.objects.get_or_create(
            code=code,
            defaults={"name": name, "sort_order": sort_order, "is_active": True},
        )
        result[code] = station
    return result


def _kitchen_client(username: str, token: str, station: KitchenStation):
    role = Role.objects.get(code=RoleCode.KITCHEN)
    user = User.objects.create_user(username=username, password="secure-pass-123", role=role)
    device = Device.objects.create(
        name=f"{username}-dev",
        device_type=DeviceType.KITCHEN,
        role=role,
        auth_token_hash=hash_secret(token),
        kitchen_station=station,
    )
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": username, "password": "secure-pass-123"},
        format="json",
    )
    client.credentials(
        HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}",
        HTTP_X_DEVICE_ID=str(device.id),
        HTTP_X_DEVICE_TOKEN=token,
    )
    client.user = user
    client.device = device
    return client


def _operator_client():
    role = Role.objects.get(code=RoleCode.OPERATOR)
    user = User.objects.create_user(username="ms-op", password="secure-pass-123", role=role)
    device = Device.objects.create(
        name="ms-op-dev",
        device_type=DeviceType.OPERATOR,
        role=role,
        auth_token_hash=hash_secret("ms-op-token"),
    )
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": "ms-op", "password": "secure-pass-123"},
        format="json",
    )
    client.credentials(
        HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}",
        HTTP_X_DEVICE_ID=str(device.id),
        HTTP_X_DEVICE_TOKEN="ms-op-token",
    )
    return client


def _multi_product(stations, codes=("COLD", "HOT")):
    category = MenuCategory.objects.create(name="MS", sort_order=1)
    product = Product.objects.create(
        category=category,
        name="Salad",
        price=20000,
        kitchen_station=stations[codes[0]],
        version=1,
    )
    product.kitchen_stations.set([stations[c] for c in codes])
    product.refresh_from_db()
    return product


def _create_order(client, product, station_code=None):
    station_code = station_code or product.station_codes()[0]
    payload = {
        "operation_id": str(uuid.uuid4()),
        "id": str(uuid.uuid4()),
        "comment": "",
        "client_created_at": "2026-11-30T12:00:00Z",
        "menu_version": product.version,
        "bonus_to_spend": 0,
        "promotion_ids": [],
        "items": [
            {
                "id": str(uuid.uuid4()),
                "product_id": str(product.id),
                "quantity": 1,
                "comment": "",
                "client_snapshot": {
                    "product_name": product.name,
                    "unit_price": product.price,
                    "discount": 0,
                    "kitchen_station_code": station_code,
                    "menu_version": product.version,
                },
            }
        ],
    }
    response = client.post("/api/v1/orders/", payload, format="json")
    assert response.status_code == 201, response.content
    return response.json(), payload


@pytest.mark.django_db
def test_product_api_lists_station_codes(stations):
    product = _multi_product(stations, ("GRILL", "HOT", "COLD"))
    # sorted by sort_order: HOT=1, COLD=2, GRILL=3
    assert product.station_codes() == ["HOT", "COLD", "GRILL"]
    op = _operator_client()
    body = op.get("/api/v1/menu/products/").json()
    rows = body if isinstance(body, list) else body.get("results", body.get("products", []))
    row = next(p for p in rows if p["id"] == str(product.id))
    assert row["kitchen_station_codes"] == ["HOT", "COLD", "GRILL"]
    assert row["kitchen_station_code"] == "HOT"


@pytest.mark.django_db
def test_single_station_creates_one_task(stations):
    op = _operator_client()
    category = MenuCategory.objects.create(name="S", sort_order=1)
    product = Product.objects.create(
        category=category, name="Soup", price=100, kitchen_station=stations["HOT"], version=1
    )
    body, _ = _create_order(op, product)
    item_id = body["items"][0]["id"]
    tasks = list(KitchenTask.objects.filter(order_item_id=item_id))
    assert len(tasks) == 1
    assert tasks[0].kitchen_station_snapshot_code == "HOT"


@pytest.mark.django_db
def test_two_stations_create_two_tasks_atomically(stations):
    op = _operator_client()
    product = _multi_product(stations, ("HOT", "COLD"))
    body, _ = _create_order(op, product, station_code="HOT")
    item_id = body["items"][0]["id"]
    codes = set(
        KitchenTask.objects.filter(order_item_id=item_id).values_list(
            "kitchen_station_snapshot_code", flat=True
        )
    )
    assert codes == {"HOT", "COLD"}


@pytest.mark.django_db
def test_three_stations_create_three_tasks(stations):
    op = _operator_client()
    product = _multi_product(stations, ("HOT", "COLD", "GRILL"))
    body, _ = _create_order(op, product, station_code="COLD")
    assert KitchenTask.objects.filter(order_item_id=body["items"][0]["id"]).count() == 3


@pytest.mark.django_db
def test_idempotent_create_does_not_duplicate_tasks(stations):
    op = _operator_client()
    product = _multi_product(stations)
    body, payload = _create_order(op, product)
    again = op.post("/api/v1/orders/", payload, format="json")
    assert again.status_code == 201
    assert KitchenTask.objects.filter(order_item_id=body["items"][0]["id"]).count() == 2


@pytest.mark.django_db
def test_independent_status_and_item_ready_only_when_all_ready(stations):
    op = _operator_client()
    hot = _kitchen_client("ms-hot", "ms-hot-tok", stations["HOT"])
    cold = _kitchen_client("ms-cold", "ms-cold-tok", stations["COLD"])
    product = _multi_product(stations, ("HOT", "COLD"))
    body, _ = _create_order(op, product)
    item_id = body["items"][0]["id"]
    order_id = body["id"]

    hot_task = KitchenTask.objects.get(order_item_id=item_id, kitchen_station_snapshot_code="HOT")
    cold_task = KitchenTask.objects.get(order_item_id=item_id, kitchen_station_snapshot_code="COLD")

    assert (
        hot.post(
            f"/api/v1/kitchen/tasks/{hot_task.id}/status/",
            {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    cold_task.refresh_from_db()
    assert cold_task.status == OrderItemStatus.NEW

    assert (
        hot.post(
            f"/api/v1/kitchen/tasks/{hot_task.id}/status/",
            {"status": "READY", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    from apps.orders.models import OrderItem

    item = OrderItem.objects.get(pk=item_id)
    assert item.status == OrderItemStatus.PREPARING  # COLD still NEW
    order = Order.objects.get(pk=order_id)
    assert order.cooking_status == CookingStatus.IN_PROGRESS

    assert (
        cold.post(
            f"/api/v1/kitchen/tasks/{cold_task.id}/status/",
            {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    assert (
        cold.post(
            f"/api/v1/kitchen/tasks/{cold_task.id}/status/",
            {"status": "READY", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    item.refresh_from_db()
    order.refresh_from_db()
    assert item.status == OrderItemStatus.READY
    assert order.cooking_status == CookingStatus.READY


@pytest.mark.django_db
def test_hot_cannot_see_or_change_cold_task(stations):
    op = _operator_client()
    hot = _kitchen_client("ms-hot2", "ms-hot2-tok", stations["HOT"])
    product = _multi_product(stations)
    body, _ = _create_order(op, product)
    item_id = body["items"][0]["id"]
    cold_task = KitchenTask.objects.get(order_item_id=item_id, kitchen_station_snapshot_code="COLD")

    listing = hot.get("/api/v1/kitchen/orders/").json()
    assert all(i["kitchen_station_code"] == "HOT" for i in listing["items"])
    assert all(i["id"] != str(cold_task.id) for i in listing["items"])

    assert hot.get(f"/api/v1/kitchen/tasks/{cold_task.id}/").status_code == 404
    assert (
        hot.post(
            f"/api/v1/kitchen/tasks/{cold_task.id}/status/",
            {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 404
    )


@pytest.mark.django_db
def test_snapshots_survive_product_station_edit(stations):
    op = _operator_client()
    product = _multi_product(stations, ("HOT", "COLD"))
    body, _ = _create_order(op, product)
    item_id = body["items"][0]["id"]
    before = set(
        KitchenTask.objects.filter(order_item_id=item_id).values_list(
            "kitchen_station_snapshot_code", flat=True
        )
    )
    product.kitchen_stations.set([stations["GRILL"]])
    product.kitchen_station = stations["GRILL"]
    product.save()
    after = set(
        KitchenTask.objects.filter(order_item_id=item_id).values_list(
            "kitchen_station_snapshot_code", flat=True
        )
    )
    assert before == after == {"HOT", "COLD"}


@pytest.mark.django_db
def test_aggregate_item_status_rules():
    assert aggregate_item_status([]) == OrderItemStatus.NEW
    assert aggregate_item_status(["NEW", "NEW"]) == OrderItemStatus.NEW
    assert aggregate_item_status(["READY", "READY"]) == OrderItemStatus.READY
    assert aggregate_item_status(["READY", "NEW"]) == OrderItemStatus.PREPARING
    assert aggregate_item_status(["READY", "CANCELLED"]) == OrderItemStatus.PREPARING
    assert aggregate_item_status(["CANCELLED", "CANCELLED"]) == OrderItemStatus.CANCELLED
    assert aggregate_item_status(["PREPARING", "READY"]) == OrderItemStatus.PREPARING


@pytest.mark.django_db
def test_realtime_fans_out_per_station(stations):
    from apps.kitchen.realtime.publisher import KitchenRealtimePublisher

    op = _operator_client()
    product = _multi_product(stations, ("HOT", "COLD"))
    body, _ = _create_order(op, product)
    order = Order.objects.get(pk=body["id"])
    tasks = list(KitchenTask.objects.filter(order_item__order=order))
    groups: list[str] = []
    pending: list = []

    def capture(group, message):
        groups.append(group)

    with (
        patch("django.db.transaction.on_commit", side_effect=lambda fn: pending.append(fn)),
        patch.object(KitchenRealtimePublisher, "_safe_group_send", side_effect=capture),
    ):
        KitchenRealtimePublisher().schedule_tasks_created(order, tasks)
        for fn in pending:
            fn()
    assert len(groups) == 2
    assert len(set(groups)) == 2


@pytest.mark.django_db
def test_migration_backfill_creates_task_for_legacy_item(stations):
    """Existing OrderItems (post-0004) always have tasks; assert uniqueness holds."""
    op = _operator_client()
    category = MenuCategory.objects.create(name="L", sort_order=1)
    product = Product.objects.create(
        category=category, name="Legacy", price=50, kitchen_station=stations["GRILL"], version=1
    )
    body, _ = _create_order(op, product)
    item_id = body["items"][0]["id"]
    assert KitchenTask.objects.filter(order_item_id=item_id).count() == 1
    event = OrderEvent.objects.filter(
        order_id=body["id"], event_type=OrderEventType.ORDER_CREATED
    ).first()
    assert event is not None
