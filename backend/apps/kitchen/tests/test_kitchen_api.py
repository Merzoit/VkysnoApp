from __future__ import annotations

import uuid
from concurrent.futures import ThreadPoolExecutor

import pytest
from django.contrib.auth import get_user_model
from django.db import connection
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.devices.models import Device, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation
from apps.menu.models import MenuCategory, Product
from apps.orders.models import (
    CookingStatus,
    Order,
    OrderEvent,
    OrderEventType,
    OrderItem,
    OrderItemStatus,
    PaymentStatus,
)
from apps.orders.services.processing import OrderProcessingService, build_create_command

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


@pytest.fixture
def catalog(stations):
    category = MenuCategory.objects.create(name="Mains", sort_order=1, is_active=True)
    hot = Product.objects.create(
        category=category,
        name="Burger",
        price=50000,
        kitchen_station=stations["HOT"],
        version=1,
    )
    cold = Product.objects.create(
        category=category,
        name="Salad",
        price=20000,
        kitchen_station=stations["COLD"],
        version=1,
    )
    grill = Product.objects.create(
        category=category,
        name="Steak",
        price=90000,
        kitchen_station=stations["GRILL"],
        version=1,
    )
    return {"category": category, "hot": hot, "cold": cold, "grill": grill}


def _auth_client(
    *,
    username: str,
    role_code: str,
    device_type: str,
    token: str,
    station=None,
    is_active: bool = True,
):
    role, _ = Role.objects.get_or_create(code=role_code, defaults={"name": role_code})
    user = User.objects.create_user(username=username, password="secure-pass-123", role=role)
    device = Device.objects.create(
        name=f"{username}-dev",
        device_type=device_type,
        role=role,
        auth_token_hash=hash_secret(token),
        kitchen_station=station,
        is_active=is_active,
    )
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": username, "password": "secure-pass-123"},
        format="json",
    )
    assert login.status_code == 200
    client.credentials(
        HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}",
        HTTP_X_DEVICE_ID=str(device.id),
        HTTP_X_DEVICE_TOKEN=token,
    )
    client.user = user
    client.device = device
    return client


@pytest.fixture
def kitchen_hot(db, stations):
    return _auth_client(
        username="kit-hot",
        role_code=RoleCode.KITCHEN,
        device_type=DeviceType.KITCHEN,
        token="hot-token",
        station=stations["HOT"],
    )


@pytest.fixture
def kitchen_cold(db, stations):
    return _auth_client(
        username="kit-cold",
        role_code=RoleCode.KITCHEN,
        device_type=DeviceType.KITCHEN,
        token="cold-token",
        station=stations["COLD"],
    )


@pytest.fixture
def kitchen_grill(db, stations):
    return _auth_client(
        username="kit-grill",
        role_code=RoleCode.KITCHEN,
        device_type=DeviceType.KITCHEN,
        token="grill-token",
        station=stations["GRILL"],
    )


@pytest.fixture
def operator_client(db, stations):
    return _auth_client(
        username="kit-op",
        role_code=RoleCode.OPERATOR,
        device_type=DeviceType.OPERATOR,
        token="op-token",
        station=None,
    )


def _create_multi_station_order(user, device, catalog):
    order_id = uuid.uuid4()
    op_id = uuid.uuid4()
    items = []
    for product in (catalog["hot"], catalog["cold"], catalog["grill"]):
        items.append(
            {
                "id": str(uuid.uuid4()),
                "product_id": str(product.id),
                "quantity": 1,
                "comment": f"note-{product.kitchen_station.code}",
                "client_snapshot": {
                    "product_name": product.name,
                    "unit_price": product.price,
                    "discount": 0,
                    "kitchen_station_code": product.kitchen_station.code,
                    "menu_version": product.version,
                },
            }
        )
    payload = {
        "operation_id": str(op_id),
        "id": str(order_id),
        "comment": "",
        "client_created_at": "2026-11-30T12:00:00Z",
        "menu_version": 1,
        "bonus_to_spend": 0,
        "promotion_ids": [],
        "items": items,
    }
    return OrderProcessingService().create(
        build_create_command(payload), user=user, device=device
    )


@pytest.fixture
def mixed_order(operator_client, catalog):
    return _create_multi_station_order(operator_client.user, operator_client.device, catalog)


@pytest.mark.django_db
def test_station_isolation(kitchen_hot, kitchen_cold, kitchen_grill, mixed_order):
    hot = kitchen_hot.get("/api/v1/kitchen/orders/").json()
    cold = kitchen_cold.get("/api/v1/kitchen/orders/").json()
    grill = kitchen_grill.get("/api/v1/kitchen/orders/").json()
    assert hot["station"] == "HOT"
    assert cold["station"] == "COLD"
    assert grill["station"] == "GRILL"
    assert {i["product_name"] for i in hot["items"]} == {"Burger"}
    assert {i["product_name"] for i in cold["items"]} == {"Salad"}
    assert {i["product_name"] for i in grill["items"]} == {"Steak"}


@pytest.mark.django_db
def test_list_hides_ready_and_cancelled_by_default(kitchen_hot, mixed_order):
    from apps.kitchen.models import KitchenTask

    item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    task = KitchenTask.objects.get(order_item=item, kitchen_station_snapshot_code="HOT")
    task.status = OrderItemStatus.READY
    task.save(update_fields=["status", "updated_at"])
    item.status = OrderItemStatus.READY
    item.save(update_fields=["status"])
    listing = kitchen_hot.get("/api/v1/kitchen/orders/").json()
    assert listing["items"] == []
    filtered = kitchen_hot.get("/api/v1/kitchen/orders/?status=READY").json()
    assert len(filtered["items"]) == 1
    assert filtered["items"][0]["status"] == "READY"


@pytest.mark.django_db
def test_device_without_station_denied(db, stations, catalog, operator_client):
    role = Role.objects.get(code=RoleCode.KITCHEN)
    user = User.objects.create_user(username="no-station", password="secure-pass-123", role=role)
    device = Device.objects.create(
        name="broken",
        device_type=DeviceType.KITCHEN,
        role=role,
        auth_token_hash=hash_secret("ns-token"),
        kitchen_station=None,
    )
    # Bypass model clean for test setup
    Device.objects.filter(pk=device.pk).update(kitchen_station=None)
    device.refresh_from_db()
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": "no-station", "password": "secure-pass-123"},
        format="json",
    )
    client.credentials(
        HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}",
        HTTP_X_DEVICE_ID=str(device.id),
        HTTP_X_DEVICE_TOKEN="ns-token",
    )
    assert client.get("/api/v1/kitchen/orders/").status_code == 403


@pytest.mark.django_db
def test_detail_own_ok_foreign_404(kitchen_hot, kitchen_cold, mixed_order):
    hot_item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    cold_item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="COLD")
    ok = kitchen_hot.get(f"/api/v1/kitchen/items/{hot_item.id}/")
    assert ok.status_code == 200
    assert ok.json()["product_name"] == "Burger"
    assert "payment" not in ok.json()
    assert kitchen_hot.get(f"/api/v1/kitchen/items/{cold_item.id}/").status_code == 404


@pytest.mark.django_db
def test_status_transitions(kitchen_hot, mixed_order):
    item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    r1 = kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    assert r1.status_code == 200
    assert r1.json()["status"] == "PREPARING"
    mixed_order.refresh_from_db()
    assert mixed_order.cooking_status == CookingStatus.IN_PROGRESS

    r2 = kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "READY", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    assert r2.status_code == 200
    assert r2.json()["status"] == "READY"


@pytest.mark.django_db
def test_cancel_transitions_and_forbidden(kitchen_hot, mixed_order):
    item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    assert (
        kitchen_hot.post(
            f"/api/v1/kitchen/items/{item.id}/status/",
            {"status": "CANCELLED", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    assert (
        kitchen_hot.post(
            f"/api/v1/kitchen/items/{item.id}/status/",
            {"status": "READY", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 409
    )

    item2 = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="COLD")
    # Use hot client on cold item → 404
    assert (
        kitchen_hot.post(
            f"/api/v1/kitchen/items/{item2.id}/status/",
            {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 404
    )


@pytest.mark.django_db
def test_preparing_to_cancelled(kitchen_hot, mixed_order):
    item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    r = kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "CANCELLED", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    assert r.status_code == 200
    assert r.json()["status"] == "CANCELLED"


@pytest.mark.django_db
def test_ready_to_preparing_rejected(kitchen_hot, mixed_order):
    item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "READY", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    bad = kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    assert bad.status_code == 409
    assert bad.json()["error"]["code"] == "ORDER_STATE_ERROR"


@pytest.mark.django_db
def test_noop_receipt_blocks_operation_reuse(kitchen_hot, kitchen_cold, mixed_order):
    from apps.kitchen.exceptions import KitchenIdempotencyConflictError
    from apps.kitchen.models import KitchenStatusIdempotencyReceipt
    from apps.kitchen.services.status import KitchenStatusService

    item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    other = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="COLD")

    op_a = str(uuid.uuid4())
    assert (
        kitchen_hot.post(
            f"/api/v1/kitchen/items/{item.id}/status/",
            {"status": "PREPARING", "operation_id": op_a},
            format="json",
        ).status_code
        == 200
    )
    events_after_a = OrderEvent.objects.filter(
        event_type=OrderEventType.ITEM_STATUS_CHANGED
    ).count()

    op_b = str(uuid.uuid4())
    noop = kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "PREPARING", "operation_id": op_b},
        format="json",
    )
    assert noop.status_code == 200
    assert (
        OrderEvent.objects.filter(event_type=OrderEventType.ITEM_STATUS_CHANGED).count()
        == events_after_a
    )
    receipt_b = KitchenStatusIdempotencyReceipt.objects.get(operation_id=op_b)
    assert receipt_b.status_changed is False
    assert receipt_b.order_item_id == item.id

    conflict_ready = kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "READY", "operation_id": op_b},
        format="json",
    )
    assert conflict_ready.status_code == 409
    assert conflict_ready.json()["error"]["code"] == "IDEMPOTENCY_CONFLICT"

    with pytest.raises(KitchenIdempotencyConflictError):
        KitchenStatusService().update_status(
            other.id,
            status="PREPARING",
            operation_id=uuid.UUID(op_b),
            user=kitchen_cold.user,
            device=kitchen_cold.device,
        )

    item.refresh_from_db()
    assert item.status == OrderItemStatus.PREPARING
    assert (
        OrderEvent.objects.filter(event_type=OrderEventType.ITEM_STATUS_CHANGED).count()
        == events_after_a
    )


@pytest.mark.django_db
def test_same_status_replay_no_duplicate_event(kitchen_hot, mixed_order):
    item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    op = str(uuid.uuid4())
    kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "PREPARING", "operation_id": op},
        format="json",
    )
    events = OrderEvent.objects.filter(event_type=OrderEventType.ITEM_STATUS_CHANGED).count()
    again = kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    assert again.status_code == 200
    assert (
        OrderEvent.objects.filter(event_type=OrderEventType.ITEM_STATUS_CHANGED).count()
        == events
    )


@pytest.mark.django_db
def test_operation_id_payload_conflict(kitchen_hot, mixed_order):
    item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    op = str(uuid.uuid4())
    assert (
        kitchen_hot.post(
            f"/api/v1/kitchen/items/{item.id}/status/",
            {"status": "PREPARING", "operation_id": op},
            format="json",
        ).status_code
        == 200
    )
    conflict = kitchen_hot.post(
        f"/api/v1/kitchen/items/{item.id}/status/",
        {"status": "CANCELLED", "operation_id": op},
        format="json",
    )
    assert conflict.status_code == 409
    assert conflict.json()["error"]["code"] == "IDEMPOTENCY_CONFLICT"


@pytest.mark.django_db
def test_order_recompute_rules(kitchen_hot, kitchen_cold, kitchen_grill, mixed_order):
    hot = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    cold = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="COLD")
    grill = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="GRILL")
    payment_before = mixed_order.payment_status
    total_before = mixed_order.total

    assert mixed_order.cooking_status == CookingStatus.NEW

    kitchen_hot.post(
        f"/api/v1/kitchen/items/{hot.id}/status/",
        {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    mixed_order.refresh_from_db()
    assert mixed_order.cooking_status == CookingStatus.IN_PROGRESS

    assert (
        kitchen_hot.post(
            f"/api/v1/kitchen/items/{hot.id}/status/",
            {"status": "READY", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    assert (
        kitchen_cold.post(
            f"/api/v1/kitchen/items/{cold.id}/status/",
            {"status": "PREPARING", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    assert (
        kitchen_cold.post(
            f"/api/v1/kitchen/items/{cold.id}/status/",
            {"status": "READY", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    assert (
        kitchen_grill.post(
            f"/api/v1/kitchen/items/{grill.id}/status/",
            {"status": "CANCELLED", "operation_id": str(uuid.uuid4())},
            format="json",
        ).status_code
        == 200
    )
    mixed_order.refresh_from_db()
    assert mixed_order.cooking_status == CookingStatus.READY
    assert mixed_order.payment_status == payment_before
    assert mixed_order.total == total_before
    assert OrderItem.objects.get(pk=hot.id).status == OrderItemStatus.READY
    assert OrderItem.objects.get(pk=grill.id).status == OrderItemStatus.CANCELLED


@pytest.mark.django_db
def test_all_cancelled_order_status(kitchen_hot, kitchen_cold, kitchen_grill, mixed_order):
    for code, client in (
        ("HOT", kitchen_hot),
        ("COLD", kitchen_cold),
        ("GRILL", kitchen_grill),
    ):
        item = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code=code)
        client.post(
            f"/api/v1/kitchen/items/{item.id}/status/",
            {"status": "CANCELLED", "operation_id": str(uuid.uuid4())},
            format="json",
        )
    mixed_order.refresh_from_db()
    assert mixed_order.cooking_status == CookingStatus.CANCELLED
    assert mixed_order.payment_status == PaymentStatus.UNPAID


@pytest.mark.django_db
def test_cancel_one_item_does_not_cancel_order(kitchen_hot, mixed_order):
    hot = OrderItem.objects.get(order=mixed_order, kitchen_station_snapshot_code="HOT")
    kitchen_hot.post(
        f"/api/v1/kitchen/items/{hot.id}/status/",
        {"status": "CANCELLED", "operation_id": str(uuid.uuid4())},
        format="json",
    )
    mixed_order.refresh_from_db()
    assert mixed_order.cooking_status == CookingStatus.IN_PROGRESS
    others = OrderItem.objects.filter(order=mixed_order).exclude(pk=hot.id)
    assert all(i.status == OrderItemStatus.NEW for i in others)


@pytest.mark.django_db
def test_permissions_matrix(kitchen_hot, mixed_order, operator_client, stations):
    anon = APIClient()
    assert anon.get("/api/v1/kitchen/orders/").status_code in (401, 403)

    jwt_only = APIClient()
    login = jwt_only.post(
        "/api/v1/auth/login/",
        {"username": "kit-hot", "password": "secure-pass-123"},
        format="json",
    )
    jwt_only.credentials(HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}")
    assert jwt_only.get("/api/v1/kitchen/orders/").status_code == 403

    assert operator_client.get("/api/v1/kitchen/orders/").status_code == 403

    admin = _auth_client(
        username="kit-admin",
        role_code=RoleCode.ADMIN,
        device_type=DeviceType.OPERATOR,
        token="admin-token",
    )
    assert admin.get("/api/v1/kitchen/orders/").status_code == 403

    assert kitchen_hot.get("/api/v1/kitchen/orders/").status_code == 200

    # inactive device
    kitchen_hot.device.is_active = False
    kitchen_hot.device.save(update_fields=["is_active"])
    assert kitchen_hot.get("/api/v1/kitchen/orders/").status_code == 403


@pytest.mark.django_db(transaction=True)
def test_concurrent_status_update_consistent(catalog, stations):
    role_op, _ = Role.objects.get_or_create(
        code=RoleCode.OPERATOR, defaults={"name": "Operator"}
    )
    role_k, _ = Role.objects.get_or_create(
        code=RoleCode.KITCHEN, defaults={"name": "Kitchen"}
    )
    op_user = User.objects.create_user(username="c-op", password="x", role=role_op)
    op_device = Device.objects.create(
        name="c-op-dev",
        device_type=DeviceType.OPERATOR,
        role=role_op,
        auth_token_hash=hash_secret("c-op"),
    )
    order = _create_multi_station_order(op_user, op_device, catalog)
    item = OrderItem.objects.get(order=order, kitchen_station_snapshot_code="HOT")
    kit_user = User.objects.create_user(username="c-kit", password="x", role=role_k)
    kit_device = Device.objects.create(
        name="c-kit-dev",
        device_type=DeviceType.KITCHEN,
        role=role_k,
        auth_token_hash=hash_secret("c-kit"),
        kitchen_station=stations["HOT"],
    )

    from apps.kitchen.services.status import KitchenStatusService

    results = []
    errors = []

    def worker():
        connection.close()
        try:
            KitchenStatusService().update_status(
                item.id,
                status=OrderItemStatus.PREPARING,
                operation_id=uuid.uuid4(),
                user=kit_user,
                device=kit_device,
            )
            results.append("ok")
        except Exception as exc:  # noqa: BLE001
            errors.append(exc)
        finally:
            connection.close()

    with ThreadPoolExecutor(max_workers=5) as pool:
        futures = [pool.submit(worker) for _ in range(5)]
        for f in futures:
            f.result()

    assert not errors, errors
    item.refresh_from_db()
    assert item.status == OrderItemStatus.PREPARING
    assert (
        OrderEvent.objects.filter(
            order=order,
            event_type=OrderEventType.ITEM_STATUS_CHANGED,
            payload__item_id=str(item.id),
            payload__to_status=OrderItemStatus.PREPARING,
        ).count()
        == 1
    )
    order.refresh_from_db()
    assert order.cooking_status == CookingStatus.IN_PROGRESS


@pytest.mark.django_db(transaction=True)
def test_concurrent_noop_same_operation_id(catalog, stations):
    from apps.kitchen.models import KitchenStatusIdempotencyReceipt
    from apps.kitchen.services.status import KitchenStatusService

    role_op, _ = Role.objects.get_or_create(
        code=RoleCode.OPERATOR, defaults={"name": "Operator"}
    )
    role_k, _ = Role.objects.get_or_create(
        code=RoleCode.KITCHEN, defaults={"name": "Kitchen"}
    )
    op_user = User.objects.create_user(username="n-op", password="x", role=role_op)
    op_device = Device.objects.create(
        name="n-op-dev",
        device_type=DeviceType.OPERATOR,
        role=role_op,
        auth_token_hash=hash_secret("n-op"),
    )
    order = _create_multi_station_order(op_user, op_device, catalog)
    item = OrderItem.objects.get(order=order, kitchen_station_snapshot_code="HOT")
    kit_user = User.objects.create_user(username="n-kit", password="x", role=role_k)
    kit_device = Device.objects.create(
        name="n-kit-dev",
        device_type=DeviceType.KITCHEN,
        role=role_k,
        auth_token_hash=hash_secret("n-kit"),
        kitchen_station=stations["HOT"],
    )

    # First transition to PREPARING
    KitchenStatusService().update_status(
        item.id,
        status=OrderItemStatus.PREPARING,
        operation_id=uuid.uuid4(),
        user=kit_user,
        device=kit_device,
    )
    events_before = OrderEvent.objects.filter(
        event_type=OrderEventType.ITEM_STATUS_CHANGED
    ).count()
    op_noop = uuid.uuid4()
    results = []
    errors = []

    def worker():
        connection.close()
        try:
            KitchenStatusService().update_status(
                item.id,
                status=OrderItemStatus.PREPARING,
                operation_id=op_noop,
                user=kit_user,
                device=kit_device,
            )
            results.append("ok")
        except Exception as exc:  # noqa: BLE001
            errors.append(exc)
        finally:
            connection.close()

    with ThreadPoolExecutor(max_workers=5) as pool:
        futures = [pool.submit(worker) for _ in range(5)]
        for f in futures:
            f.result()

    assert not errors, errors
    assert len(results) == 5
    assert KitchenStatusIdempotencyReceipt.objects.filter(operation_id=op_noop).count() == 1
    assert (
        OrderEvent.objects.filter(event_type=OrderEventType.ITEM_STATUS_CHANGED).count()
        == events_before
    )
