from __future__ import annotations

import uuid
from concurrent.futures import ThreadPoolExecutor

import pytest
from django.contrib.auth import get_user_model
from django.db import connection
from rest_framework.test import APIClient

from apps.accounts.models import Role, RoleCode
from apps.core.models import AuditLog
from apps.devices.models import Device, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation
from apps.menu.models import MenuCategory, Product
from apps.orders.models import (
    CookingStatus,
    Order,
    OrderEvent,
    OrderEventType,
    OrderItem,
    OrderSource,
    PaymentStatus,
)
from apps.orders.services.numbering import next_order_number

User = get_user_model()


@pytest.fixture
def stations(db):
    # get_or_create: TransactionTestCase-style tests flush seed rows from migrations.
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
    category = MenuCategory.objects.create(name="Soups", sort_order=1, is_active=True)
    product = Product.objects.create(
        category=category,
        name="Borscht",
        price=35000,
        kitchen_station=stations["HOT"],
        sort_order=1,
        is_active=True,
        is_available=True,
        version=3,
    )
    return {"category": category, "product": product}


def _auth_client(username: str, password: str, role_code: str, device_token: str, device_type=DeviceType.OPERATOR):
    role = Role.objects.get(code=role_code)
    user = User.objects.create_user(username=username, password=password, role=role)
    device = Device.objects.create(
        name=f"{username}-device",
        device_type=device_type,
        role=role,
        auth_token_hash=hash_secret(device_token),
        kitchen_station=(
            KitchenStation.objects.get(code="HOT") if device_type == DeviceType.KITCHEN else None
        ),
    )
    client = APIClient()
    login = client.post(
        "/api/v1/auth/login/",
        {"username": username, "password": password},
        format="json",
    )
    assert login.status_code == 200
    client.credentials(
        HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}",
        HTTP_X_DEVICE_ID=str(device.id),
        HTTP_X_DEVICE_TOKEN=device_token,
    )
    client.user = user
    client.device = device
    return client


@pytest.fixture
def operator_client(db):
    return _auth_client("ord-op", "secure-pass-123", RoleCode.OPERATOR, "ord-device-token")


@pytest.fixture
def admin_client(db):
    return _auth_client("ord-admin", "secure-pass-123", RoleCode.ADMIN, "ord-admin-token")


@pytest.fixture
def kitchen_client(db):
    return _auth_client(
        "ord-kitchen",
        "secure-pass-123",
        RoleCode.KITCHEN,
        "ord-kitchen-token",
        device_type=DeviceType.KITCHEN,
    )


def _create_payload(product: Product, *, order_id=None, op_id=None, unit_price=None, menu_version=None, **overrides):
    order_id = order_id or uuid.uuid4()
    op_id = op_id or uuid.uuid4()
    item_id = overrides.pop("item_id", uuid.uuid4())
    payload = {
        "operation_id": str(op_id),
        "id": str(order_id),
        "customer_id": None,
        "comment": "table 5",
        "client_created_at": "2026-11-30T12:00:00Z",
        "menu_version": menu_version if menu_version is not None else product.version,
        "bonus_to_spend": 0,
        "promotion_ids": [],
        "items": [
            {
                "id": str(item_id),
                "product_id": str(product.id),
                "quantity": 2,
                "comment": "",
                "client_snapshot": {
                    "product_name": product.name,
                    "unit_price": unit_price if unit_price is not None else product.price,
                    "discount": 0,
                    "kitchen_station_code": product.kitchen_station.code,
                    "menu_version": menu_version if menu_version is not None else product.version,
                },
            }
        ],
    }
    payload.update(overrides)
    return payload


@pytest.mark.django_db
def test_create_order_server_authoritative_totals(operator_client, catalog):
    product = catalog["product"]
    payload = _create_payload(product)
    response = operator_client.post("/api/v1/orders/", payload, format="json")
    assert response.status_code == 201, response.content
    body = response.json()
    assert body["source"] == OrderSource.INTERNAL_OPERATOR
    assert body["payment_status"] == PaymentStatus.UNPAID
    assert body["cooking_status"] == CookingStatus.NEW
    assert body["subtotal"] == 70000
    assert body["total"] == 70000
    assert body["discount_total"] == 0
    assert body["items"][0]["unit_price_snapshot"] == 35000
    assert body["items"][0]["product_name_snapshot"] == "Borscht"
    assert body["created_by_user_id"] == str(operator_client.user.id)
    assert body["created_by_device_id"] == str(operator_client.device.id)
    assert any(e["event_type"] == OrderEventType.ORDER_CREATED for e in body["events"])


@pytest.mark.django_db
def test_price_conflict_when_snapshot_differs(operator_client, catalog):
    product = catalog["product"]
    payload = _create_payload(product, unit_price=1)
    response = operator_client.post("/api/v1/orders/", payload, format="json")
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "PRICE_CONFLICT"
    assert Order.objects.count() == 0


@pytest.mark.django_db
def test_menu_version_stale(operator_client, catalog):
    product = catalog["product"]
    payload = _create_payload(product, menu_version=product.version - 1)
    # keep unit_price/name/station matching so only version fails
    payload["items"][0]["client_snapshot"]["unit_price"] = product.price
    payload["items"][0]["client_snapshot"]["product_name"] = product.name
    payload["items"][0]["client_snapshot"]["kitchen_station_code"] = product.kitchen_station.code
    payload["items"][0]["client_snapshot"]["menu_version"] = product.version - 1
    response = operator_client.post("/api/v1/orders/", payload, format="json")
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "MENU_VERSION_STALE"


@pytest.mark.django_db
def test_idempotent_replay_same_payload(operator_client, catalog):
    product = catalog["product"]
    payload = _create_payload(product)
    first = operator_client.post("/api/v1/orders/", payload, format="json")
    second = operator_client.post("/api/v1/orders/", payload, format="json")
    assert first.status_code == 201
    assert second.status_code == 201
    assert first.json()["id"] == second.json()["id"]
    assert Order.objects.count() == 1
    assert OrderEvent.objects.filter(event_type=OrderEventType.ORDER_CREATED).count() == 1


@pytest.mark.django_db
def test_idempotency_conflict_different_payload(operator_client, catalog):
    product = catalog["product"]
    order_id = uuid.uuid4()
    op_id = uuid.uuid4()
    first = _create_payload(product, order_id=order_id, op_id=op_id, comment="a")
    second = _create_payload(product, order_id=order_id, op_id=op_id, comment="b")
    assert operator_client.post("/api/v1/orders/", first, format="json").status_code == 201
    conflict = operator_client.post("/api/v1/orders/", second, format="json")
    assert conflict.status_code == 409
    assert conflict.json()["error"]["code"] == "IDEMPOTENCY_CONFLICT"
    assert Order.objects.count() == 1


@pytest.mark.django_db(transaction=True)
def test_concurrent_identical_creates_one_order(catalog):
    from apps.orders.services.processing import OrderProcessingService, build_create_command

    product = catalog["product"]
    role, _ = Role.objects.get_or_create(
        code=RoleCode.OPERATOR, defaults={"name": "Operator"}
    )
    user = User.objects.create_user(
        username=f"conc-user-{uuid.uuid4().hex[:8]}",
        password="secure-pass-123",
        role=role,
    )
    device = Device.objects.create(
        name="conc-device",
        device_type=DeviceType.OPERATOR,
        role=role,
        auth_token_hash=hash_secret("conc-token"),
    )
    payload = _create_payload(product)
    command = build_create_command(payload)
    results: list[Order] = []
    errors: list[BaseException] = []

    def worker():
        connection.close()
        try:
            order = OrderProcessingService().create(command, user=user, device=device)
            results.append(order)
        except BaseException as exc:  # noqa: BLE001 — collect for assertion
            errors.append(exc)
        finally:
            connection.close()

    with ThreadPoolExecutor(max_workers=5) as pool:
        futures = [pool.submit(worker) for _ in range(5)]
        for f in futures:
            f.result()

    assert not errors, errors
    assert Order.objects.count() == 1
    assert len(results) == 5
    assert len({o.id for o in results}) == 1
    assert OrderEvent.objects.filter(event_type=OrderEventType.ORDER_CREATED).count() == 1


@pytest.mark.django_db
def test_order_number_uses_sequence(operator_client, catalog):
    product = catalog["product"]
    n1 = next_order_number()
    n2 = next_order_number()
    assert n2 == n1 + 1
    response = operator_client.post("/api/v1/orders/", _create_payload(product), format="json")
    assert response.status_code == 201
    assert response.json()["number"] >= n2 + 1


@pytest.mark.django_db
def test_bonus_rejected(operator_client, catalog):
    product = catalog["product"]
    payload = _create_payload(product, bonus_to_spend=100)
    response = operator_client.post("/api/v1/orders/", payload, format="json")
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "BONUS_REDEEM_REQUIRED"


@pytest.mark.django_db
def test_confirm_payment_atomic_and_idempotent(operator_client, catalog):
    product = catalog["product"]
    created = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    ).json()
    op = str(uuid.uuid4())
    body = {
        "operation_id": op,
        "payment_method": "CASH_EXTERNAL",
        "payment_reference": "r1",
        "paid_at": "2026-11-30T12:05:00Z",
    }
    first = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/", body, format="json"
    )
    second = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/", body, format="json"
    )
    assert first.status_code == 200
    assert second.status_code == 200
    assert first.json()["payment_status"] == PaymentStatus.PAID
    assert first.json()["payment_confirmation_source"] == "OPERATOR_MANUAL"
    assert first.json()["payment_confirmed_by_id"] == str(operator_client.user.id)
    assert OrderEvent.objects.filter(event_type=OrderEventType.PAYMENT_CONFIRMED).count() == 1
    assert AuditLog.objects.filter(action="PAYMENT_CONFIRMED", entity_id=created["id"]).count() == 1

    other = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/",
        {
            "operation_id": str(uuid.uuid4()),
            "payment_method": "CARD_EXTERNAL",
        },
        format="json",
    )
    assert other.status_code == 200
    assert OrderEvent.objects.filter(event_type=OrderEventType.PAYMENT_CONFIRMED).count() == 1
    assert AuditLog.objects.filter(action="PAYMENT_CONFIRMED", entity_id=created["id"]).count() == 1


@pytest.mark.django_db
def test_cancel_does_not_change_payment_status(operator_client, catalog):
    product = catalog["product"]
    created = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    ).json()
    operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/",
        {"operation_id": str(uuid.uuid4()), "payment_method": "CASH_EXTERNAL"},
        format="json",
    )
    cancelled = operator_client.post(f"/api/v1/orders/{created['id']}/cancel/", {}, format="json")
    assert cancelled.status_code == 200
    body = cancelled.json()
    assert body["cooking_status"] == CookingStatus.CANCELLED
    assert body["payment_status"] == PaymentStatus.PAID
    assert body["items"][0]["status"] == "CANCELLED"
    assert any(e["event_type"] == OrderEventType.ORDER_CANCELLED for e in body["events"])


@pytest.mark.django_db
def test_snapshots_survive_product_changes_and_delete(operator_client, catalog, stations):
    product = catalog["product"]
    created = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    ).json()
    order_id = created["id"]
    product.name = "Renamed"
    product.price = 99999
    product.kitchen_station = stations["GRILL"]
    product.is_active = False
    product.version = 99
    product.save()
    product_id = product.id
    Product.objects.filter(pk=product_id).delete()

    detail = operator_client.get(f"/api/v1/orders/{order_id}/")
    assert detail.status_code == 200
    item = detail.json()["items"][0]
    assert item["product_name_snapshot"] == "Borscht"
    assert item["unit_price_snapshot"] == 35000
    assert item["kitchen_station_snapshot_code"] == "HOT"
    assert item["product_id"] is None
    assert detail.json()["total"] == 70000


@pytest.mark.django_db
def test_permissions_require_operator_and_device(catalog, kitchen_client, operator_client):
    product = catalog["product"]
    payload = _create_payload(product)

    anon = APIClient()
    assert anon.post("/api/v1/orders/", payload, format="json").status_code in (401, 403)

    jwt_only = APIClient()
    login = jwt_only.post(
        "/api/v1/auth/login/",
        {"username": "ord-op", "password": "secure-pass-123"},
        format="json",
    )
    jwt_only.credentials(HTTP_AUTHORIZATION=f"Bearer {login.json()['access']}")
    assert jwt_only.post("/api/v1/orders/", payload, format="json").status_code == 403

    assert kitchen_client.post("/api/v1/orders/", payload, format="json").status_code == 403

    created = operator_client.post("/api/v1/orders/", payload, format="json")
    assert created.status_code == 201
    assert kitchen_client.get(f"/api/v1/orders/{created.json()['id']}/").status_code == 403
    assert (
        kitchen_client.post(
            f"/api/v1/orders/{created.json()['id']}/confirm-payment/",
            {"operation_id": str(uuid.uuid4()), "payment_method": "CASH_EXTERNAL"},
            format="json",
        ).status_code
        == 403
    )


@pytest.mark.django_db
def test_client_cannot_set_source_or_payment_on_create(operator_client, catalog):
    product = catalog["product"]
    payload = _create_payload(product)
    payload["source"] = "EXTERNAL_DATABASE"
    payload["payment_status"] = "PAID"
    payload["created_by_user_id"] = str(uuid.uuid4())
    response = operator_client.post("/api/v1/orders/", payload, format="json")
    assert response.status_code == 201
    body = response.json()
    assert body["source"] == OrderSource.INTERNAL_OPERATOR
    assert body["payment_status"] == PaymentStatus.UNPAID
    assert body["created_by_user_id"] == str(operator_client.user.id)


@pytest.mark.django_db
def test_list_and_detail(operator_client, catalog):
    product = catalog["product"]
    created = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    ).json()
    listing = operator_client.get("/api/v1/orders/")
    assert listing.status_code == 200
    assert any(o["id"] == created["id"] for o in listing.json()["orders"])
    detail = operator_client.get(f"/api/v1/orders/{created['id']}/")
    assert detail.status_code == 200
    assert detail.json()["number"] == created["number"]


@pytest.mark.django_db
def test_unavailable_product_rejected(operator_client, catalog):
    product = catalog["product"]
    product.is_available = False
    product.save(update_fields=["is_available"])
    response = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    )
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "VALIDATION_ERROR"


@pytest.mark.django_db
def test_inactive_product_rejected(operator_client, catalog):
    product = catalog["product"]
    product.is_active = False
    product.save(update_fields=["is_active"])
    response = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    )
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "VALIDATION_ERROR"


@pytest.mark.django_db
def test_inactive_category_rejected(operator_client, catalog):
    product = catalog["product"]
    category = catalog["category"]
    category.is_active = False
    category.save(update_fields=["is_active"])
    response = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    )
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "VALIDATION_ERROR"


@pytest.mark.django_db
def test_menu_version_future_client_rejected(operator_client, catalog):
    product = catalog["product"]
    future = product.version + 5
    payload = _create_payload(product, menu_version=future)
    response = operator_client.post("/api/v1/orders/", payload, format="json")
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "MENU_VERSION_STALE"
    assert Order.objects.count() == 0


@pytest.mark.django_db
def test_menu_version_current_accepted(operator_client, catalog):
    product = catalog["product"]
    payload = _create_payload(product, menu_version=product.version)
    response = operator_client.post("/api/v1/orders/", payload, format="json")
    assert response.status_code == 201
    assert response.json()["menu_version_snapshot"] == product.version


@pytest.mark.django_db
def test_confirm_payment_legacy_empty_hash_is_conflict(operator_client, catalog):
    """PAID orders with operation_id but empty payment_request_hash cannot replay safely."""
    product = catalog["product"]
    created = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    ).json()
    op = uuid.uuid4()
    order = Order.objects.get(pk=created["id"])
    order.payment_status = PaymentStatus.PAID
    order.payment_method = "CASH_EXTERNAL"
    order.payment_reference = "legacy-ref"
    order.payment_operation_id = op
    order.payment_request_hash = ""
    order.payment_confirmation_source = "OPERATOR_MANUAL"
    order.payment_confirmed_by = operator_client.user
    order.save(
        update_fields=[
            "payment_status",
            "payment_method",
            "payment_reference",
            "payment_operation_id",
            "payment_request_hash",
            "payment_confirmation_source",
            "payment_confirmed_by",
            "updated_at",
        ]
    )
    events_before = OrderEvent.objects.filter(order_id=order.id).count()
    audits_before = AuditLog.objects.filter(
        action="PAYMENT_CONFIRMED", entity_id=str(order.id)
    ).count()

    response = operator_client.post(
        f"/api/v1/orders/{order.id}/confirm-payment/",
        {
            "operation_id": str(op),
            "payment_method": "CASH_EXTERNAL",
            "payment_reference": "legacy-ref",
        },
        format="json",
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "IDEMPOTENCY_CONFLICT"

    order.refresh_from_db()
    assert order.payment_status == PaymentStatus.PAID
    assert order.payment_method == "CASH_EXTERNAL"
    assert order.payment_reference == "legacy-ref"
    assert order.payment_operation_id == op
    assert order.payment_request_hash == ""
    assert OrderEvent.objects.filter(order_id=order.id).count() == events_before
    assert (
        AuditLog.objects.filter(
            action="PAYMENT_CONFIRMED", entity_id=str(order.id)
        ).count()
        == audits_before
    )


@pytest.mark.django_db
def test_confirm_payment_idempotency_conflict_changed_method(operator_client, catalog):
    product = catalog["product"]
    created = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    ).json()
    op = str(uuid.uuid4())
    first = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/",
        {
            "operation_id": op,
            "payment_method": "CASH_EXTERNAL",
            "payment_reference": "r1",
            "paid_at": "2026-11-30T12:05:00Z",
        },
        format="json",
    )
    assert first.status_code == 200
    conflict = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/",
        {
            "operation_id": op,
            "payment_method": "CARD_EXTERNAL",
            "payment_reference": "r1",
            "paid_at": "2026-11-30T12:05:00Z",
        },
        format="json",
    )
    assert conflict.status_code == 409
    assert conflict.json()["error"]["code"] == "IDEMPOTENCY_CONFLICT"
    assert OrderEvent.objects.filter(event_type=OrderEventType.PAYMENT_CONFIRMED).count() == 1


@pytest.mark.django_db
def test_confirm_payment_idempotency_conflict_changed_reference(operator_client, catalog):
    product = catalog["product"]
    created = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    ).json()
    op = str(uuid.uuid4())
    first = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/",
        {
            "operation_id": op,
            "payment_method": "CASH_EXTERNAL",
            "payment_reference": "r1",
            "paid_at": "2026-11-30T12:05:00Z",
        },
        format="json",
    )
    assert first.status_code == 200
    conflict = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/",
        {
            "operation_id": op,
            "payment_method": "CASH_EXTERNAL",
            "payment_reference": "r2",
            "paid_at": "2026-11-30T12:05:00Z",
        },
        format="json",
    )
    assert conflict.status_code == 409
    assert conflict.json()["error"]["code"] == "IDEMPOTENCY_CONFLICT"


@pytest.mark.django_db
def test_confirm_payment_different_op_keeps_original_fields(operator_client, catalog):
    product = catalog["product"]
    created = operator_client.post(
        "/api/v1/orders/", _create_payload(product), format="json"
    ).json()
    first_op = str(uuid.uuid4())
    first = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/",
        {
            "operation_id": first_op,
            "payment_method": "CASH_EXTERNAL",
            "payment_reference": "orig-ref",
            "paid_at": "2026-11-30T12:05:00Z",
        },
        format="json",
    )
    assert first.status_code == 200
    second = operator_client.post(
        f"/api/v1/orders/{created['id']}/confirm-payment/",
        {
            "operation_id": str(uuid.uuid4()),
            "payment_method": "CARD_EXTERNAL",
            "payment_reference": "other-ref",
            "paid_at": "2026-11-30T13:00:00Z",
        },
        format="json",
    )
    assert second.status_code == 200
    body = second.json()
    assert body["payment_method"] == "CASH_EXTERNAL"
    assert body["payment_reference"] == "orig-ref"
    assert body["payment_operation_id"] == first_op
    assert OrderEvent.objects.filter(event_type=OrderEventType.PAYMENT_CONFIRMED).count() == 1
    assert AuditLog.objects.filter(action="PAYMENT_CONFIRMED", entity_id=created["id"]).count() == 1


@pytest.mark.django_db(transaction=True)
def test_create_waits_for_product_lock_and_rejects_stale_price(catalog):
    """
    Product rows are locked with select_for_update during create.
    A concurrent price change that holds the row first becomes visible to create,
    so a client snapshot with the old price is rejected (PRICE_CONFLICT).
    """
    import threading
    import time

    from django.db import transaction as db_transaction

    from apps.orders.exceptions import PriceConflictError
    from apps.orders.services.processing import OrderProcessingService, build_create_command

    product = catalog["product"]
    role, _ = Role.objects.get_or_create(
        code=RoleCode.OPERATOR, defaults={"name": "Operator"}
    )
    user = User.objects.create_user(
        username=f"lock-user-{uuid.uuid4().hex[:8]}",
        password="secure-pass-123",
        role=role,
    )
    device = Device.objects.create(
        name="lock-device",
        device_type=DeviceType.OPERATOR,
        role=role,
        auth_token_hash=hash_secret("lock-token"),
    )
    payload = _create_payload(product)
    locked = threading.Event()
    outcomes: list[str] = []
    errors: list[BaseException] = []

    def hold_and_bump_price():
        connection.close()
        try:
            with db_transaction.atomic():
                locked_product = Product.objects.select_for_update().get(pk=product.pk)
                locked.set()
                time.sleep(0.25)
                locked_product.price = 99900
                locked_product.save(update_fields=["price"])
        except BaseException as exc:  # noqa: BLE001
            errors.append(exc)
        finally:
            connection.close()

    def create_after_lock():
        connection.close()
        try:
            assert locked.wait(timeout=2)
            command = build_create_command(payload)
            OrderProcessingService().create(command, user=user, device=device)
            outcomes.append("created")
        except PriceConflictError:
            outcomes.append("conflict")
        except BaseException as exc:  # noqa: BLE001
            errors.append(exc)
        finally:
            connection.close()

    with ThreadPoolExecutor(max_workers=2) as pool:
        f_bump = pool.submit(hold_and_bump_price)
        f_create = pool.submit(create_after_lock)
        f_bump.result()
        f_create.result()

    assert not errors, errors
    assert outcomes == ["conflict"]
    assert Order.objects.count() == 0


@pytest.mark.django_db(transaction=True)
def test_concurrent_confirm_payment_same_operation(catalog):
    from apps.orders.services.payment import PaymentConfirmationService
    from apps.orders.services.processing import OrderProcessingService, build_create_command

    product = catalog["product"]
    role, _ = Role.objects.get_or_create(
        code=RoleCode.OPERATOR, defaults={"name": "Operator"}
    )
    user = User.objects.create_user(
        username=f"pay-user-{uuid.uuid4().hex[:8]}",
        password="secure-pass-123",
        role=role,
    )
    device = Device.objects.create(
        name="pay-device",
        device_type=DeviceType.OPERATOR,
        role=role,
        auth_token_hash=hash_secret("pay-token"),
    )
    order = OrderProcessingService().create(
        build_create_command(_create_payload(product)),
        user=user,
        device=device,
    )
    op_id = uuid.uuid4()
    results: list[Order] = []
    errors: list[BaseException] = []

    def worker():
        connection.close()
        try:
            confirmed = PaymentConfirmationService().confirm(
                order.id,
                operation_id=op_id,
                payment_method="CASH_EXTERNAL",
                payment_reference="same",
                paid_at=None,
                user=user,
                device=device,
            )
            results.append(confirmed)
        except BaseException as exc:  # noqa: BLE001
            errors.append(exc)
        finally:
            connection.close()

    with ThreadPoolExecutor(max_workers=5) as pool:
        futures = [pool.submit(worker) for _ in range(5)]
        for f in futures:
            f.result()

    assert not errors, errors
    assert len(results) == 5
    assert OrderEvent.objects.filter(
        order=order, event_type=OrderEventType.PAYMENT_CONFIRMED
    ).count() == 1
    assert AuditLog.objects.filter(
        action="PAYMENT_CONFIRMED", entity_id=str(order.id)
    ).count() == 1
