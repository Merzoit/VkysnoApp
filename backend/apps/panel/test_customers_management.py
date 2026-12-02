from datetime import date, datetime, timedelta, timezone as utc
from uuid import uuid4
from zoneinfo import ZoneInfo

import pytest
from django.test import Client
from django.urls import reverse
from django.utils import timezone

from apps.accounts.models import Role, RoleCode, User
from apps.core.models import AuditLog
from apps.customers.authentication import open_verified_session
from apps.customers.identity import digest, get_locked_customer, register_customer
from apps.customers.lifecycle import request_deletion
from apps.customers.models import Customer, CustomerSource, CustomerStatus, QRStatus, RequestStatus
from apps.kitchen.models import KitchenStation
from apps.menu.models import MenuCategory, Product
from apps.orders.models import CookingStatus, Order, OrderItem, PaymentStatus

pytestmark = pytest.mark.django_db
PHONE = "+79991234567"
BIRTH_DATE = date(1994, 4, 10)


@pytest.fixture(autouse=True)
def panel_urls(settings):
    settings.ROOT_URLCONF = "config.panel_urls"


@pytest.fixture
def administrator():
    return User.objects.create_user("customer-admin", role=Role.objects.get(code=RoleCode.ADMIN))


@pytest.fixture
def panel(client, administrator):
    client.force_login(administrator)
    return client


@pytest.fixture
def profile():
    customer, _, qr = register_customer({
        "first_name": "Алиса", "last_name": "Громова", "phone": PHONE, "birth_date": BIRTH_DATE,
        "email": "alice@example.test", "registration_source": CustomerSource.POS, "consent_source": CustomerSource.POS,
        "consent_version": "v1", "marketing_consent": True,
    }, verified_phone=True)
    return customer, qr


def path(name, *args):
    return reverse(f"panel:{name}", args=args)


def profile_data(customer, **overrides):
    return {name: getattr(customer, name) for name in ("first_name", "last_name", "phone", "birth_date", "email")} | overrides


def make_order(customer, payment=PaymentStatus.PAID, cooking=CookingStatus.READY, total=100):
    return Order.objects.create(
        id=uuid4(), number=Order.objects.count() + 1, create_operation_id=uuid4(),
        customer=customer, subtotal=total, total=total, menu_version_snapshot=1,
        payment_status=payment, cooking_status=cooking,
    )


@pytest.mark.parametrize("role", [RoleCode.OPERATOR, RoleCode.KITCHEN])
def test_customer_routes_require_admin(client, profile, role):
    customer, _ = profile
    reads = [
        path("customers"), path("customer", customer.pk), path("customer_edit", customer.pk),
        path("customer_qr", customer.pk), path("customer_deletions"),
    ]
    for route in reads:
        assert client.get(route).status_code == 302
    client.force_login(User.objects.create_user("restricted", role=Role.objects.get(code=role)))
    for route in reads:
        assert client.get(route).status_code == 403
    for route in (
        path("customer_edit", customer.pk), path("customer_block", customer.pk), path("customer_unblock", customer.pk),
        path("customer_qr_rotate", customer.pk), path("customer_deletion_review", customer.pk, uuid4()),
    ):
        assert client.post(route).status_code == 403


def test_customer_writes_require_csrf_and_post(administrator, profile):
    customer, _ = profile
    csrf = Client(enforce_csrf_checks=True)
    csrf.force_login(administrator)
    routes = [
        path("customer_block", customer.pk), path("customer_unblock", customer.pk),
        path("customer_qr_rotate", customer.pk), path("customer_deletion_review", customer.pk, uuid4()),
    ]
    for route in [*routes, path("customer_edit", customer.pk)]:
        assert csrf.post(route).status_code == 403
    for route in routes:
        assert csrf.get(route).status_code == 405


def test_customer_search_filters_totals_and_pagination(panel, profile):
    customer, _ = profile
    Customer.objects.filter(pk=customer.pk).update(created_at=datetime(2026, 8, 1, tzinfo=utc.utc))
    dead = Customer.objects.create(first_name="", phone="", birth_date=None, status=CustomerStatus.DELETED,
                                   registration_source=CustomerSource.WEBSITE)
    Customer.objects.bulk_create([
        Customer(first_name=f"Customer {i}", phone="", birth_date=BIRTH_DATE, registration_source=CustomerSource.MOBILE_APP)
        for i in range(25)
    ])
    Customer.objects.exclude(pk=customer.pk).update(created_at=datetime(2026, 8, 2, tzinfo=utc.utc))
    make_order(customer, total=3500)
    make_order(customer, payment=PaymentStatus.UNPAID, total=5000)
    make_order(customer, cooking=CookingStatus.CANCELLED, total=8000)
    for q in ("Алиса", "Громова", "8 (999) 123-45-67", str(customer.pk)):
        response = panel.get(path("customers"), {"q": q})
        assert list(response.context["page"]) == [customer]
        assert response.context["page"][0].purchases == {"customer_id": customer.pk, "count": 1, "total": 3500}
    filtered = panel.get(path("customers"), {
        "status": "ACTIVE", "source": "POS", "verified": "yes", "date_from": "2026-08-01", "date_to": "2026-08-01",
    })
    assert list(filtered.context["page"]) == [customer]
    assert len(panel.get(path("customers")).context["page"]) == 25
    assert panel.get(path("customers"), {"sort": "oldest"}).context["page"][0] == customer
    assert len(panel.get(path("customers"), {"page": 2}).context["page"]) == 2
    deleted = panel.get(path("customers"), {"status": "DELETED"})
    assert list(deleted.context["page"]) == [dead] and "DELETED" in deleted.content.decode()


def test_customer_card_and_order_link_hide_secrets(panel, profile):
    customer, raw = profile
    token = customer.qr_tokens.get()
    order = make_order(customer, total=3500)
    for _ in range(25):
        make_order(customer)
    make_order(customer, payment=PaymentStatus.UNPAID)
    make_order(customer, cooking=CookingStatus.CANCELLED)
    session = open_verified_session(customer.pk, PHONE)
    AuditLog.objects.create(action="CUSTOMER_UPDATED", entity_type="customer", entity_id=str(customer.pk),
                            payload={"fields": ["email", "private-payload"], "raw": raw})
    response = panel.get(path("customer", customer.pk))
    assert response.status_code == 200 and len(response.context["page"]) == 25
    assert "no-store" in response["Cache-Control"]
    body = response.content.decode()
    for expected in ("alice@example.test", "PERSONAL_DATA", "v1", "CUSTOMER_UPDATED", "ACTIVE", "Показать QR"):
        assert expected in body
    assert "<img" not in body
    for value in (raw, token.token_hash, session["access"], session["refresh"], "private-payload"):
        assert value not in body
    second = panel.get(path("customer", customer.pk), {"page": 2})
    assert list(second.context["page"]) == [order]
    assert path("customer", customer.pk) + "#purchases" in panel.get(path("order", order.pk)).content.decode()


def test_edit_profile_validates_and_revokes_sessions(panel, profile):
    customer, _ = profile
    open_verified_session(customer.pk, PHONE)
    Customer.objects.filter(pk=customer.pk).update(email_verified=True)
    url = path("customer_edit", customer.pk)
    other = Customer.objects.create(first_name="Другой", phone="+79991234568", phone_verified=True,
                                    birth_date=BIRTH_DATE, registration_source=CustomerSource.POS)
    for invalid in ("2024-02-31", (timezone.localdate() + timedelta(days=1)).isoformat()):
        assert panel.post(url, profile_data(customer, birth_date=invalid)).context["form"].has_error("birth_date")
    assert panel.post(url, profile_data(customer, phone=other.phone)).context["form"].has_error("phone")
    assert panel.post(url, {}).status_code == 200
    assert panel.post(url, profile_data(customer)).status_code == 302
    assert not AuditLog.objects.filter(action__in=["CUSTOMER_UPDATED", "CUSTOMER_PHONE_CHANGED"]).exists()
    changes = profile_data(customer, first_name="Алена", last_name="Ким", birth_date="1993-10-12",
                           email="new@example.test", phone="8 (999) 123 45 69")
    assert panel.post(url, changes).status_code == 302
    assert panel.post(url, changes).status_code == 302
    customer.refresh_from_db()
    assert (customer.first_name, customer.last_name, customer.birth_date, customer.email) == (
        "Алена", "Ким", date(1993, 10, 12), "new@example.test",
    )
    assert customer.phone == "+79991234569" and not customer.phone_verified and not customer.email_verified
    assert customer.sessions.get().revoked_at
    assert AuditLog.objects.get(action="CUSTOMER_PHONE_CHANGED").payload == {}
    assert AuditLog.objects.get(action="CUSTOMER_UPDATED").payload == {
        "fields": ["first_name", "last_name", "birth_date", "email"],
    }


def test_qr_png_no_cache_rotation_and_stale_post(panel, profile, settings):
    customer, raw = profile
    token = customer.qr_tokens.get()
    qr = path("customer_qr", customer.pk)
    image = panel.get(qr)
    assert image.status_code == 200 and image["Content-Type"] == "image/png"
    assert image.content.startswith(b"\x89PNG\r\n\x1a\n") and "no-store" in image["Cache-Control"]
    assert raw.encode() not in image.content and token.token_hash.encode() not in image.content
    assert panel.get(qr).content == image.content and customer.qr_tokens.count() == 1
    detail = path("customer", customer.pk)
    rotate = path("customer_qr_rotate", customer.pk)
    data = {"confirm": "1", "version": panel.get(detail).context["qr_version"]}
    assert panel.post(rotate, {"version": data["version"]}).status_code == 302
    key = settings.CUSTOMER_QR_ENCRYPTION_KEY
    settings.CUSTOMER_QR_ENCRYPTION_KEY = ""
    assert panel.get(qr).status_code == 503
    assert panel.post(rotate, data).status_code == 302
    assert customer.qr_tokens.count() == 1
    settings.CUSTOMER_QR_ENCRYPTION_KEY = key
    assert panel.post(rotate, data).status_code == 302
    assert panel.post(rotate, data).status_code == 302
    token.refresh_from_db()
    active = customer.qr_tokens.get(status=QRStatus.ACTIVE)
    assert token.status == QRStatus.REVOKED and active.token_hash != digest(raw)
    assert customer.qr_tokens.count() == 2 and AuditLog.objects.filter(action="CUSTOMER_QR_ROTATED").count() == 1
    assert panel.get(qr).content != image.content


def test_temporary_and_indefinite_blocks_use_customer_lifecycle(panel, profile):
    customer, _ = profile
    open_verified_session(customer.pk, PHONE)
    block = path("customer_block", customer.pk)
    current_qr = customer.qr_tokens.get()
    assert panel.post(block, {"reason": "Проверка", "until": "2000-01-01T10:00", "confirm": 1}).status_code == 302
    assert not AuditLog.objects.filter(action="CUSTOMER_BLOCKED").exists()
    with timezone.override(ZoneInfo("Europe/Moscow")):
        local = timezone.localtime() + timedelta(days=1)
        data = {"reason": "Проверка", "until": local.strftime("%Y-%m-%dT%H:%M"), "confirm": 1}
        assert panel.post(block, data).status_code == 302
    customer.refresh_from_db()
    assert customer.status == CustomerStatus.BLOCKED and customer.block_until == local.replace(second=0, microsecond=0)
    assert customer.sessions.get().revoked_at and panel.get(path("customer_qr", customer.pk)).status_code == 404
    assert customer.qr_tokens.get() == current_qr
    Customer.objects.filter(pk=customer.pk).update(block_until=timezone.now() - timedelta(seconds=1))
    assert panel.get(path("customer", customer.pk)).status_code == 200
    customer.refresh_from_db()
    assert customer.status == CustomerStatus.BLOCKED
    assert get_locked_customer(customer.pk).status == CustomerStatus.ACTIVE
    assert AuditLog.objects.get(action="CUSTOMER_UNBLOCKED").payload == {"automatic": True}
    assert panel.post(block, {"reason": "Бессрочно", "confirm": 1}).status_code == 302
    customer.refresh_from_db()
    assert customer.status == CustomerStatus.BLOCKED and customer.block_until is None
    assert panel.post(path("customer_unblock", customer.pk), {"confirm": 1}).status_code == 302
    assert panel.get(path("customer_qr", customer.pk)).status_code == 200


@pytest.mark.parametrize("decision", ["approve", "reject"])
def test_deletion_review_is_confirmed_and_preserves_receipts(panel, profile, decision):
    customer, _ = profile
    order = make_order(customer, total=1200)
    station = KitchenStation.objects.get(code="HOT")
    product = Product.objects.create(name="Soup", category=MenuCategory.objects.create(name="Main"),
                                     price=1200, kitchen_station=station)
    item = OrderItem.objects.create(
        id=uuid4(), order=order, product=product, product_name_snapshot="Original soup",
        unit_price_snapshot=1200, quantity=1, menu_version_snapshot=1, kitchen_station_snapshot_code=station.code,
    )
    open_verified_session(customer.pk, PHONE)
    deletion = request_deletion(customer)
    assert list(panel.get(path("customer_deletions"), {"status": "PENDING"}).context["page"]) == [deletion]
    assert panel.get(path("customer_qr", customer.pk)).status_code == 404
    review = path("customer_deletion_review", customer.pk, deletion.pk)
    assert panel.post(review, {"decision": decision}).status_code == 302
    if decision == "reject":
        assert panel.post(review, {"decision": decision, "confirm": 1}).status_code == 302
    deletion.refresh_from_db()
    assert deletion.status == RequestStatus.PENDING
    data = {"decision": decision, "confirm": 1, "reason": "Проверено"}
    assert panel.post(review, data).status_code == 302
    assert panel.post(review, data).status_code == 302
    customer.refresh_from_db()
    deletion.refresh_from_db()
    event = "CUSTOMER_DELETION_APPROVED" if decision == "approve" else "CUSTOMER_DELETION_REJECTED"
    assert AuditLog.objects.filter(action=event).count() == 1
    if decision == "approve":
        assert deletion.status == RequestStatus.RESOLVED and customer.status == CustomerStatus.DELETED
        assert not customer.phone and not customer.first_name and not customer.last_name and not customer.email
        assert customer.birth_date is None and customer.qr_tokens.get().status == QRStatus.REVOKED
        assert customer.sessions.get().revoked_at and panel.get(path("customer_qr", customer.pk)).status_code == 404
    else:
        assert deletion.status == RequestStatus.REJECTED and customer.status == CustomerStatus.ACTIVE
        assert deletion.rejection_reason == "Проверено" and customer.phone == PHONE
    order.refresh_from_db()
    item.refresh_from_db()
    assert (order.customer_id, order.payment_status, order.total) == (customer.pk, PaymentStatus.PAID, 1200)
    assert (item.product_name_snapshot, item.unit_price_snapshot) == ("Original soup", 1200)
