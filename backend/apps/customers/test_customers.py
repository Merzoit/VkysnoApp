import logging
import secrets
from concurrent.futures import ThreadPoolExecutor
from datetime import date, timedelta
from threading import Barrier
from uuid import uuid4

import pytest
from django.db import IntegrityError, connections, transaction
from django.utils import timezone
from rest_framework.test import APIClient
from rest_framework_simplejwt.tokens import AccessToken

from apps.accounts.models import Role, RoleCode, User
from apps.core.models import AuditLog
from apps.devices.models import Device, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation, KitchenTask
from apps.menu.models import MenuCategory, Product
from apps.orders.models import CookingStatus, Order, OrderItem, PaymentStatus

from .authentication import confirm_session_for_qr, open_verified_session
from .errors import CustomerError
from .identity import confirm_verified_phone, digest, register_customer, resolve_verified_match
from .logging import CustomerAccessLogFilter
from .models import (
    ConsentKind, Customer, CustomerConsent, CustomerMatchRequest, CustomerOperation, CustomerQRToken,
    CustomerSession, CustomerStatus, QRStatus,
)
from .throttling import CustomerNetworkThrottle

pytestmark = pytest.mark.django_db
ROOT = "/api/v1/customers/"
ADMIN = "/api/v1/panel/customers/"
PHONE = "+79991234567"


@pytest.fixture(autouse=True)
def isolated_throttles(settings):
    settings.CACHES = {
        **settings.CACHES,
        "customer_throttling": {
            "BACKEND": "django.core.cache.backends.locmem.LocMemCache",
            "LOCATION": str(uuid4()),
        },
    }


def registration(**fields):
    return {
        "first_name": "Example", "phone": PHONE, "birth_date": "1994-01-02", "email": "example@example.test",
        "registration_source": "POS", "consent_source": "POS", "consent_version": "v1", **fields,
    }


def registration_service(**fields):
    return registration(birth_date=date(1994, 1, 2), **fields)


def make_staff(role_code, *, registered_device=False):
    role, _ = Role.objects.get_or_create(code=role_code, defaults={"name": role_code})
    user = User.objects.create_user(username=f"user-{uuid4()}", role=role)
    client = APIClient()
    headers = {"HTTP_AUTHORIZATION": f"Bearer {AccessToken.for_user(user)}"}
    device = None
    if registered_device:
        token = secrets.token_urlsafe(32)
        device = Device.objects.create(
            name="Tablet", role=role, device_type=DeviceType.OPERATOR, auth_token_hash=hash_secret(token),
        )
        headers.update(HTTP_X_DEVICE_ID=str(device.pk), HTTP_X_DEVICE_TOKEN=token)
    client.credentials(**headers)
    return client, user, device


@pytest.fixture
def operator():
    return make_staff(RoleCode.OPERATOR, registered_device=True)


@pytest.fixture
def admin():
    return make_staff(RoleCode.ADMIN)[0]


def verified_account(phone=PHONE):
    return register_customer(registration_service(phone=phone), verified_phone=True)


def customer_client(credentials):
    client = APIClient()
    client.credentials(HTTP_AUTHORIZATION=f"Customer {credentials['access']}")
    return client


def make_order(product, **fields):
    return {
        "operation_id": str(uuid4()), "id": str(uuid4()), "menu_version": product.version, "items": [{
            "id": str(uuid4()), "product_id": str(product.pk), "quantity": 1,
            "client_snapshot": {
                "product_name": product.name, "unit_price": product.price, "discount": 0,
                "kitchen_station_code": product.kitchen_station.code, "menu_version": product.version,
            },
        }], **fields,
    }


@pytest.fixture
def product():
    station, _ = KitchenStation.objects.get_or_create(code="HOT", defaults={"name": "Hot"})
    category = MenuCategory.objects.create(name="Catalog")
    return Product.objects.create(name="Soup", category=category, kitchen_station=station, price=35000)


def test_pos_registration_and_lookup(operator):
    client, user, _ = operator
    response = client.post(ROOT + "register/", registration(
        phone="8 (999) 123-45-67", marketing_consent=False,
    ), format="json")
    assert response.status_code == 201, response.content
    raw = response.data["qr_token"]
    customer = Customer.objects.get()
    assert customer.phone == PHONE and not customer.phone_verified
    assert str(customer.pk) not in raw
    token = CustomerQRToken.objects.get(customer=customer)
    assert token.token_hash == digest(raw)
    assert list(CustomerConsent.objects.filter(operator=user).values_list("kind", "accepted")) == [
        (ConsentKind.PERSONAL_DATA, True), (ConsentKind.MARKETING, False),
    ]
    for query in ({"phone": "9991234567"}, {"qr_token": raw}):
        found = client.get(ROOT + "lookup/", query)
        assert found.status_code == 200 and str(found.data["id"]) == str(customer.pk)
        assert set(found.data) == {"id", "first_name", "last_name", "status"}
    assert client.get(ROOT + "lookup/", HTTP_X_CUSTOMER_QR=raw).status_code == 200
    verified = client.post(ROOT + "qr/verify/", {"qr_token": raw}, format="json")
    assert verified.data["exists"] and verified.data["valid"]
    assert raw not in str(list(AuditLog.objects.values("payload")))
    assert "no-store" in response["Cache-Control"]


def test_pos_online_registration_replays_same_operation(operator, admin):
    client = operator[0]
    data = registration(operation_id=str(uuid4()))
    first = client.post(ROOT + "register/", data, format="json")
    replay = client.post(ROOT + "register/", data, format="json")
    assert first.status_code == replay.status_code == 201
    assert first.data == replay.data
    assert Customer.objects.count() == CustomerQRToken.objects.count() == CustomerOperation.objects.count() == 1
    assert CustomerConsent.objects.count() == 1
    conflict = client.post(ROOT + "register/", {**data, "first_name": "Other"}, format="json")
    assert conflict.status_code == 409 and conflict.data["error"]["code"] == "IDEMPOTENCY_CONFLICT"
    assert admin.post(ADMIN + f"{first.data['id']}/qr/rotate/").status_code == 200
    after_rotation = client.post(ROOT + "register/", data, format="json")
    assert after_rotation.data["id"] == first.data["id"] and "qr_token" not in after_rotation.data


def test_qr_display_requires_access_and_detects_ciphertext_tampering(operator, admin, settings):
    customer, _, raw = verified_account()
    _, _, other_raw = verified_account("+79991234568")
    own = customer_client(open_verified_session(customer.pk, PHONE))
    path = ROOT + "me/qr/"
    for _ in range(2):
        response = own.get(path)
        assert response.data == {"qr_token": raw}
        assert "no-store" in response["Cache-Control"] and other_raw not in response.content.decode()
    assert operator[0].get(path).status_code == 401
    assert APIClient().get(path).status_code == 401
    assert operator[0].get(ROOT + "qr/display/", {"phone": PHONE}).data == {"qr_token": raw}
    assert APIClient().get(ROOT + "qr/display/", {"phone": PHONE}).status_code in (401, 403)
    token = CustomerQRToken.objects.get(customer=customer)
    ciphertext = bytes(token.encrypted_token)
    assert raw.encode() not in ciphertext and token.token_hash not in response.content.decode()
    CustomerQRToken.objects.filter(pk=token.pk).update(encrypted_token=ciphertext[:-1] + bytes([ciphertext[-1] ^ 1]))
    error = own.get(path)
    assert error.status_code == 503 and error.data["error"]["code"] == "QR_STORAGE_UNAVAILABLE"
    assert raw not in error.content.decode() and token.token_hash not in error.content.decode()
    settings.CUSTOMER_QR_ENCRYPTION_KEY = "invalid"
    assert admin.post(ADMIN + f"{customer.pk}/qr/rotate/").status_code == 503
    token.refresh_from_db()
    assert token.status == QRStatus.ACTIVE and customer.qr_tokens.count() == 1
    settings.CUSTOMER_QR_ENCRYPTION_KEY = ""
    failed = operator[0].post(ROOT + "register/", registration(phone="+79991234570"), format="json")
    assert failed.status_code == 503 and Customer.objects.count() == 2
    assert raw not in str(list(AuditLog.objects.values("payload")))


@pytest.mark.parametrize("changes", [
    {"phone": "letters"}, {"birth_date": "2035-02-01"}, {"birth_date": "2023-02-29"},
    {"birth_date": None}, {"first_name": ""}, {"consent_version": ""},
    {"consent_accepted": False}, {"qr_token": "short"}, {"phone_verified": True},
])
def test_invalid_registration_is_rejected(operator, changes):
    response = operator[0].post(ROOT + "register/", registration(**changes), format="json")
    assert response.status_code == 400
    assert not Customer.objects.exists() and not AuditLog.objects.exists()


def test_unconfirmed_duplicates_never_merge(operator):
    client = operator[0]
    for _ in range(2):
        assert client.post(ROOT + "register/", registration(), format="json").status_code == 201
    assert Customer.objects.filter(phone=PHONE).count() == 2
    assert client.get(ROOT + "lookup/", {"phone": PHONE}).json()["error"]["code"] == "CUSTOMER_MATCH_REQUIRED"
    first, second = Customer.objects.order_by("created_at")
    confirm_verified_phone(first.pk, PHONE)
    with pytest.raises(CustomerError) as error:
        confirm_verified_phone(second.pk, PHONE)
    assert error.value.default_code == "CUSTOMER_SIGN_IN_REQUIRED"
    with pytest.raises(IntegrityError), transaction.atomic():
        Customer.objects.filter(pk=second.pk).update(phone_verified=True)
    assert client.post(ROOT + "register/", registration(), format="json").json()["error"]["code"] == "CUSTOMER_SIGN_IN_REQUIRED"


def test_credentials_and_channels_are_separated(operator, admin):
    pos = operator[0]
    anonymous = APIClient()
    web = registration(registration_source="WEBSITE", consent_source="WEBSITE")
    assert anonymous.post(ROOT + "register/", web, format="json").json()["error"]["code"] == "SMS_VERIFICATION_REQUIRED"
    assert anonymous.post(ROOT + "register/", registration(), format="json").status_code in (401, 403)
    assert make_staff(RoleCode.OPERATOR)[0].get(ROOT + "lookup/", {"phone": PHONE}).status_code == 403
    assert make_staff(RoleCode.KITCHEN, registered_device=True)[0].get(ROOT + "lookup/", {"phone": PHONE}).status_code == 403
    device_only = APIClient()
    staff_headers = pos._credentials
    device_only.credentials(**{name: value for name, value in staff_headers.items() if name != "HTTP_AUTHORIZATION"})
    assert device_only.get(ROOT + "lookup/", {"phone": PHONE}).status_code in (401, 403)
    customer, _, _ = verified_account()
    own = customer_client(open_verified_session(customer.pk, PHONE))
    assert own.get(ROOT + "lookup/", {"phone": PHONE}).status_code in (401, 403)
    assert pos.get(ROOT + "me/").status_code == 401
    assert pos.post(ADMIN + f"{customer.pk}/qr/rotate/").status_code == 403
    assert admin.post(ADMIN + f"{customer.pk}/qr/rotate/").status_code == 200


def test_profile_refresh_and_qr_rotation_require_own_session(operator):
    customer, _, old_qr = verified_account()
    other, _, _ = verified_account("+79991234568")
    credentials = open_verified_session(customer.pk, PHONE)
    own = customer_client(credentials)
    assert str(own.get(ROOT + "me/", {"customer_id": other.pk}).data["id"]) == str(customer.pk)
    assert own.patch(ROOT + "me/", {"customer_id": str(other.pk), "first_name": "Changed"}, format="json").status_code == 400
    assert own.patch(ROOT + "me/", {"phone": "+79990001122"}, format="json").status_code == 400
    assert own.patch(ROOT + "me/", {"first_name": "Changed"}, format="json").data["first_name"] == "Changed"
    assert own.post(ROOT + "me/qr/rotate/").status_code == 403
    session = CustomerSession.objects.get(access_hash=digest(credentials["access"]))
    confirm_session_for_qr(customer.pk, session.pk, PHONE)
    result = own.post(ROOT + "me/qr/rotate/")
    assert result.status_code == 200 and result.data["qr_token"] != old_qr
    assert own.get(ROOT + "me/qr/").data == {"qr_token": result.data["qr_token"]}
    assert own.post(ROOT + "me/qr/rotate/").status_code == 403
    status = operator[0].post(ROOT + "qr/verify/", {"qr_token": old_qr}, format="json").data
    assert status == {"exists": True, "valid": False, "customer_status": "ACTIVE"}
    assert operator[0].post(ROOT + "register/", registration(
        phone="+79991234569", qr_token=old_qr,
    ), format="json").json()["error"]["code"] == "QR_TOKEN_CONFLICT"
    assert CustomerQRToken.objects.get(token_hash=digest(old_qr)).status == QRStatus.REVOKED
    refreshed = APIClient().post(ROOT + "auth/refresh/", {"refresh": credentials["refresh"]}, format="json")
    assert refreshed.status_code == 200
    assert own.get(ROOT + "me/").status_code == 401
    assert APIClient().post(ROOT + "auth/refresh/", {"refresh": credentials["refresh"]}, format="json").status_code == 401
    assert customer_client(refreshed.data).get(ROOT + "me/").status_code == 200
    other.refresh_from_db()
    assert other.first_name == "Example"


def test_offline_sync_is_idempotent_and_preserves_original_qr(operator, admin):
    client = operator[0]
    qr = secrets.token_urlsafe(32)
    local_id = str(uuid4())
    operation = {
        "operation_id": str(uuid4()), "type": "REGISTER",
        "payload": registration(
            local_id=local_id, qr_token=qr, marketing_consent=True, consent_accepted_at="2025-01-02T12:15:00Z",
        ),
    }
    one = client.post(ROOT + "sync/", operation, format="json")
    two = client.post(ROOT + "sync/", operation, format="json")
    assert one.status_code == 200 and one.data == two.data
    assert Customer.objects.count() == CustomerQRToken.objects.count() == CustomerOperation.objects.count() == 1
    assert CustomerConsent.objects.count() == 2
    assert CustomerConsent.objects.get(kind=ConsentKind.PERSONAL_DATA).accepted_at.isoformat() == "2025-01-02T12:15:00+00:00"
    assert client.post(ROOT + "qr/verify/", {"qr_token": qr}, format="json").data["valid"]
    token = CustomerQRToken.objects.get()
    CustomerQRToken.objects.filter(pk=token.pk).update(encrypted_token=None)
    assert client.get(ROOT + "qr/display/", {"phone": PHONE}).status_code == 409
    assert client.post(ROOT + "sync/", operation, format="json").status_code == 200
    assert client.get(ROOT + "qr/display/", {"phone": PHONE}).data == {"qr_token": qr}
    assert AuditLog.objects.filter(action="CUSTOMER_QR_STORAGE_RESTORED").count() == 1
    update = {
        "operation_id": str(uuid4()), "type": "UPDATE", "payload": {"local_id": local_id, "first_name": "Offline"},
    }
    assert client.post(ROOT + "sync/", update, format="json").status_code == 200
    assert client.post(ROOT + "sync/", update, format="json").status_code == 200
    update["payload"]["first_name"] = "Changed replay"
    assert client.post(ROOT + "sync/", update, format="json").json()["error"]["code"] == "IDEMPOTENCY_CONFLICT"
    assert Customer.objects.get().first_name == "Offline"
    assert AuditLog.objects.filter(action="CUSTOMER_UPDATED").count() == 1
    assert admin.post(ADMIN + f"{one.data['id']}/qr/rotate/").status_code == 200
    replay = client.post(ROOT + "sync/", operation, format="json").data
    assert replay["qr_status"] == QRStatus.REVOKED and not replay["qr_valid"]
    assert client.post(ROOT + "qr/verify/", {"qr_token": qr}, format="json").data["valid"] is False


def test_match_preserves_offline_order_and_links_only_after_phone_proof(operator, product):
    client = operator[0]
    owner, _, primary_qr = verified_account()
    qr = secrets.token_urlsafe(32)
    local_id = str(uuid4())
    operation = {
        "operation_id": str(uuid4()), "type": "REGISTER",
        "payload": registration(local_id=local_id, qr_token=qr, first_name="Offline"),
    }
    first = client.post(ROOT + "sync/", operation, format="json")
    assert first.status_code == 409 and first.json()["error"]["code"] == "CUSTOMER_MATCH_REQUIRED"
    assert client.post(ROOT + "sync/", operation, format="json").json() == first.json()
    match = CustomerMatchRequest.objects.get()
    display = ROOT + "qr/display/"
    assert client.get(display, {"local_id": local_id}).status_code == 404
    assert Customer.objects.count() == 1 and CustomerQRToken.objects.count() == 1
    assert client.post(ROOT + "qr/verify/", {"qr_token": qr}, format="json").data["valid"] is False
    order_data = make_order(product, customer_local_id=local_id)
    response = client.post("/api/v1/orders/", order_data, format="json")
    assert response.status_code == 201, response.content
    order = Order.objects.get()
    assert order.customer is None and order.customer_match == match
    with pytest.raises(CustomerError):
        resolve_verified_match(match.pk, "+79990001234")
    resolve_verified_match(match.pk, PHONE)
    canonical = client.get(display, {"local_id": local_id})
    assert canonical.json() == {"id": str(owner.pk), "qr_token": primary_qr}
    another_device = make_staff(RoleCode.OPERATOR, registered_device=True)[0]
    assert another_device.get(display, {"local_id": local_id}).status_code == 404
    assert client.get(display, {"local_id": local_id, "phone": PHONE}).status_code == 400
    order.refresh_from_db()
    assert order.customer == owner
    assert (OrderItem.objects.get().unit_price_snapshot, KitchenTask.objects.count()) == (35000, 1)
    replay = client.post("/api/v1/orders/", order_data, format="json")
    assert replay.status_code == 201 and replay.data["customer_id"] == str(owner.pk)
    assert client.post(ROOT + "sync/", operation, format="json").data["id"] == owner.pk
    assert client.post(ROOT + "qr/verify/", {"qr_token": primary_qr}, format="json").data["valid"]
    assert AuditLog.objects.filter(action="CUSTOMER_ORDER_LINKED").count() == 1


def test_blocking_revokes_session_qr_and_order_access(operator, admin, product):
    pos = operator[0]
    customer, _, qr = verified_account()
    credentials = open_verified_session(customer.pk, PHONE)
    own = customer_client(credentials)
    assert admin.post(ADMIN + f"{customer.pk}/block/", {
        "reason": "Account review", "until": (timezone.now() + timedelta(hours=1)).isoformat(),
    }, format="json").status_code == 200
    assert own.get(ROOT + "me/").status_code == 401
    assert APIClient().post(ROOT + "auth/refresh/", {"refresh": credentials["refresh"]}, format="json").status_code == 401
    assert pos.post(ROOT + "qr/verify/", {"qr_token": qr}, format="json").data["customer_status"] == "BLOCKED"
    assert pos.post("/api/v1/orders/", make_order(product, customer_id=str(customer.pk)), format="json").status_code == 400
    Customer.objects.filter(pk=customer.pk).update(block_until=timezone.now() - timedelta(seconds=1))
    assert pos.post(ROOT + "qr/verify/", {"qr_token": qr}, format="json").data["valid"]
    assert own.get(ROOT + "me/").status_code == 401
    assert AuditLog.objects.get(action="CUSTOMER_UNBLOCKED").payload == {"automatic": True}
    assert admin.post(ADMIN + f"{customer.pk}/block/", {"reason": "Again"}, format="json").status_code == 200
    assert admin.post(ADMIN + f"{customer.pk}/unblock/").data["status"] == CustomerStatus.ACTIVE


def test_phone_lookup_reports_blocked_status_without_profile(operator, admin):
    pos = operator[0]
    customer, _, qr = verified_account()
    assert pos.get(ROOT + "lookup/", {"phone": PHONE}).data["id"] == str(customer.pk)
    assert pos.get(ROOT + "lookup/", {"phone": "+79999999998"}).status_code == 404
    assert admin.post(ADMIN + f"{customer.pk}/block/", {"reason": "Account review"}, format="json").status_code == 200
    verified = pos.post(ROOT + "qr/verify/", {"qr_token": qr}, format="json").data
    assert verified == {"exists": True, "valid": False, "customer_status": "BLOCKED"}
    for query in ({"phone": PHONE}, {"qr_token": qr}):
        response = pos.get(ROOT + "lookup/", query)
        assert response.status_code == 200 and response.data == {"status": verified["customer_status"]}
    assert pos.get(ROOT + "qr/display/", {"phone": PHONE}).status_code == 403


def test_purchase_history_and_aggregates_share_paid_non_cancelled_orders():
    customer, _, _ = verified_account()
    own = customer_client(open_verified_session(customer.pk, PHONE))
    now = timezone.now()
    for number, (payment, cooking, total) in enumerate((
        (PaymentStatus.PAID, CookingStatus.CANCELLED, 900),
        (PaymentStatus.PAID, CookingStatus.READY, 100),
        (PaymentStatus.PAID, CookingStatus.NEW, 200),
        (PaymentStatus.UNPAID, CookingStatus.READY, 800),
    )):
        order = Order.objects.create(
            id=uuid4(), number=number, customer=customer, create_operation_id=uuid4(), menu_version_snapshot=1,
            subtotal=total, total=total, payment_status=payment, cooking_status=cooking,
        )
        Order.objects.filter(pk=order.pk).update(created_at=now + timedelta(minutes=number))
    data = own.get(ROOT + "me/orders/").data
    assert [row["number"] for row in data["results"]] == [2, 1]
    assert data["count"] == data["purchases"]["count"] == 2
    assert data["purchases"]["total"] == 300
    assert data["purchases"]["first_order_at"] == now + timedelta(minutes=1)
    assert data["purchases"]["last_order_at"] == now + timedelta(minutes=2)
    assert Order.objects.filter(customer=customer).count() == 4


def test_deletion_and_purchases_preserve_orders(operator, admin, product):
    pos = operator[0]
    customer, _, qr = verified_account()
    credentials = open_verified_session(customer.pk, PHONE)
    own = customer_client(credentials)
    paid_order_id = None
    for paid, cancelled in ((True, False), (False, False), (True, True)):
        response = pos.post("/api/v1/orders/", make_order(product, customer_id=str(customer.pk)), format="json")
        assert response.status_code == 201, response.content
        if paid:
            order_id = response.data["id"]
            path = f"/api/v1/orders/{order_id}/confirm-payment/"
            assert pos.post(path, {"operation_id": str(uuid4()), "payment_method": "CASH"}, format="json").status_code == 200
            if cancelled:
                assert pos.post(f"/api/v1/orders/{order_id}/cancel/").status_code == 200
            else:
                paid_order_id = order_id
    orders = own.get(ROOT + "me/orders/").data
    assert orders["count"] == 1
    assert [row["id"] for row in orders["results"]] == [paid_order_id]
    assert orders["purchases"]["count"] == 1 and orders["purchases"]["total"] == 35000
    assert orders["purchases"]["first_order_at"] == orders["purchases"]["last_order_at"]
    for action in ("cancel", "reject", "approve"):
        deletion = own.post(ROOT + "me/deletion/").data["id"]
        pending = admin.get(ADMIN + "deletion-requests/").data["results"]
        assert [row["id"] for row in pending] == [deletion]
        if action == "cancel":
            assert own.post(ROOT + f"me/deletion/{deletion}/cancel/").data["status"] == "CANCELLED"
        else:
            review = ADMIN + f"{customer.pk}/deletion/{deletion}/review/"
            response = admin.post(review, {"approve": action == "approve", "reason": "Reviewed"}, format="json")
            assert response.data["status"] in ("RESOLVED", "REJECTED")
    customer.refresh_from_db()
    assert customer.status == CustomerStatus.DELETED
    assert not customer.first_name and not customer.phone and customer.birth_date is None
    assert Order.objects.filter(customer=customer).count() == 3
    assert set(OrderItem.objects.values_list("unit_price_snapshot", flat=True)) == {35000}
    assert own.get(ROOT + "me/").status_code == 401
    assert pos.post(ROOT + "qr/verify/", {"qr_token": qr}, format="json").data["customer_status"] == "DELETED"
    assert verified_account()[0].pk != customer.pk


@pytest.mark.django_db(transaction=True, available_apps=["apps.customers", "apps.core"])
@pytest.mark.parametrize("collision", ["phone", "qr"])
def test_concurrent_identity_conflicts(collision):
    start = Barrier(2)
    qr = secrets.token_urlsafe(32)

    def create(index):
        try:
            start.wait(timeout=5)
            register_customer(registration_service(
                phone=PHONE if collision == "phone" else f"+7999123456{index}",
                qr_token=qr if collision == "qr" else secrets.token_urlsafe(32),
            ), verified_phone=True)
            return "OK"
        except CustomerError as exc:
            return exc.default_code
        finally:
            connections.close_all()

    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(create, (7, 8)))
    assert set(results) == {"OK", "CUSTOMER_SIGN_IN_REQUIRED" if collision == "phone" else "QR_TOKEN_CONFLICT"}
    assert Customer.objects.count() == CustomerQRToken.objects.count() == 1


def test_customer_lookup_access_log_hides_queries():
    for logger, message, args in (
        ("uvicorn.access", '%s - "%s %s HTTP/%s" %d',
         ("127.0.0.1", "GET", ROOT + "lookup/?phone=private", "1.1", 200)),
        ("django.server", '"%s" %s %s', (f"GET {ROOT}lookup/?qr_token=private HTTP/1.1", 200, 30)),
    ):
        record = logging.LogRecord(logger, logging.INFO, "", 1, message, args, None)
        assert CustomerAccessLogFilter().filter(record)
        assert "private" not in record.getMessage() and ROOT + "lookup/" in record.getMessage()


def test_customer_throttling_returns_retry_after(operator, monkeypatch):
    monkeypatch.setattr(CustomerNetworkThrottle, "rate", "1/min")
    monkeypatch.setattr(CustomerNetworkThrottle, "timer", staticmethod(lambda: 123.0))
    client = operator[0]
    client.get(ROOT + "lookup/", {"phone": PHONE})
    rejected = client.get(ROOT + "lookup/", {"phone": PHONE})
    assert rejected.status_code == 429 and "Retry-After" in rejected
