from datetime import datetime, timezone
from uuid import uuid4

import pytest
from django.db import connection
from django.test.utils import CaptureQueriesContext
from django.urls import reverse

from apps.accounts.models import Role, RoleCode, User
from apps.core.models import AuditLog
from apps.devices.models import Device, DeviceType
from apps.kitchen.models import KitchenStation, KitchenTask
from apps.menu.models import MenuCategory, Product
from apps.orders.models import CookingStatus, Order, OrderEvent, OrderEventType, OrderItem, OrderItemStatus, PaymentStatus
from apps.orders.services.payment import PaymentConfirmationService

pytestmark = pytest.mark.django_db


@pytest.fixture(autouse=True)
def panel_urls(settings):
    settings.ROOT_URLCONF = "config.panel_urls"


@pytest.fixture
def admin_client(client):
    admin = User.objects.create_user("order-admin", role=Role.objects.get(code=RoleCode.ADMIN))
    client.force_login(admin)
    return client


def create_order(number, **fields):
    return Order.objects.create(**{
        "id": uuid4(), "create_operation_id": uuid4(), "number": number,
        "subtotal": 24890, "total": 24890, "menu_version_snapshot": 3, **fields,
    })


@pytest.fixture
def order_with_history():
    role = Role.objects.get(code=RoleCode.OPERATOR)
    operator = User.objects.create_user("cashier-maria", role=role)
    device = Device.objects.create(
        name="Front Tablet", role=role, device_type=DeviceType.OPERATOR,
        auth_token_hash="internal-device-hash",
    )
    order = create_order(
        501, cooking_status=CookingStatus.IN_PROGRESS, created_by_user=operator,
        created_by_device=device, comment="<script>alert(1)</script>",
        create_request_hash="internal-create-hash",
    )
    hot = KitchenStation.objects.get(code="HOT")
    cold = KitchenStation.objects.get(code="COLD")
    category = MenuCategory.objects.create(name="Меню")
    product = Product.objects.create(category=category, name="Текущее название", price=99000, kitchen_station=hot)
    item = OrderItem.objects.create(
        pk=uuid4(), order=order, product=product, product_name_snapshot="Прежнее название",
        unit_price_snapshot=12445, quantity=2, kitchen_station_snapshot_code=hot.code,
        menu_version_snapshot=3, status=OrderItemStatus.PREPARING,
    )
    hot_task = KitchenTask.objects.create(
        order_item=item, kitchen_station=hot, kitchen_station_snapshot_code="HOT", status=OrderItemStatus.READY,
    )
    KitchenTask.objects.create(
        order_item=item, kitchen_station=cold, kitchen_station_snapshot_code="COLD", status=OrderItemStatus.PREPARING,
    )
    OrderEvent.objects.create(order=order, event_type=OrderEventType.ORDER_CREATED, actor_user=operator, actor_device=device)
    OrderEvent.objects.create(
        order=order, event_type=OrderEventType.ITEM_STATUS_CHANGED,
        payload={
            "task_id": str(hot_task.pk), "item_id": str(item.pk), "station": "HOT",
            "from_status": "PREPARING", "to_status": "READY", "private": "internal-event-value",
        },
    )
    order = PaymentConfirmationService().confirm(
        order.pk, operation_id=uuid4(), payment_method="CARD_EXTERNAL",
        payment_reference="internal-payment-reference",
        paid_at=datetime(2026, 12, 1, 16, tzinfo=timezone.utc), user=operator, device=device,
    )
    return order


@pytest.mark.parametrize("role", [RoleCode.OPERATOR, RoleCode.KITCHEN])
def test_order_pages_require_admin(client, role):
    order = create_order(501)
    paths = [reverse("panel:orders"), reverse("panel:order", args=[order.pk])]
    for path in paths:
        assert client.get(path).status_code == 302
    client.force_login(User.objects.create_user("restricted", role=Role.objects.get(code=role)))
    for path in paths:
        assert client.get(path).status_code == 403


def test_order_list_search_and_filters(admin_client, order_with_history):
    order = order_with_history
    old = create_order(502, cooking_status=CookingStatus.CANCELLED)
    other_day = datetime(2026, 11, 20, 23, 59, 59, 999999, tzinfo=timezone.utc)
    Order.objects.filter(pk=old.pk).update(created_at=other_day)
    Order.objects.filter(pk=order.pk).update(created_at=datetime(2026, 11, 21, tzinfo=timezone.utc))
    url = reverse("panel:orders")
    for filters in (
        {"q": str(order.pk)}, {"q": f"#{order.number}"},
        {"cooking": "IN_PROGRESS", "payment": "PAID", "method": "card_external",
         "employee": "maria", "device": "tablet"},
    ):
        response = admin_client.get(url, filters)
        assert response.status_code == 200
        assert list(response.context["page"]) == [order]
        assert response.context["page"][0].item_count == 1
        assert "Front Tablet" in response.content.decode()
    result = admin_client.get(url, {"date_from": "2026-11-20", "date_to": "2026-11-20"})
    assert list(result.context["page"]) == [old]
    assert list(admin_client.get(url, {"sort": "oldest"}).context["page"]) == [old, order]
    assert not list(admin_client.get(url, {"q": "99999999999999999999"}).context["page"])
    bad_dates = admin_client.get(url, {"date_from": "2026-12-01", "date_to": "2026-11-20"})
    assert "date_to" in bad_dates.context["filters"].errors
    assert not list(bad_dates.context["page"])
    assert list(admin_client.get(url, {"payment": PaymentStatus.UNPAID}).context["page"]) == [old]


def test_orders_paginate_and_preserve_filters(admin_client):
    for number in range(1, 28):
        create_order(number)
    url = reverse("panel:orders")
    first = admin_client.get(url, {"sort": "oldest", "cooking": CookingStatus.NEW})
    assert [order.number for order in first.context["page"]] == list(range(1, 26))
    body = first.content.decode()
    assert "sort=oldest" in body and "cooking=NEW" in body and "page=2" in body
    second = admin_client.get(url, {"page": 2, "sort": "oldest", "cooking": CookingStatus.NEW})
    assert [order.number for order in second.context["page"]] == [26, 27]


def test_order_detail_uses_snapshots_payment_tasks_and_history(admin_client, order_with_history):
    order = order_with_history
    AuditLog.objects.create(action="PRIVATE_OTHER_ENTITY", entity_type="device", entity_id=str(order.pk))
    response = admin_client.get(reverse("panel:order", args=[order.pk]))
    assert response.status_code == 200
    context = response.context
    item, = context["items"]
    assert (item.product_name_snapshot, item.unit_price_snapshot, item.line_total) == ("Прежнее название", 12445, 24890)
    assert [(task.kitchen_station_snapshot_code, task.status) for _, task in context["tasks"]] == [
        ("HOT", "READY"), ("COLD", "PREPARING"),
    ]
    assert [(entry["source"], entry["code"]) for entry in context["history"]] == [
        ("Заказ", "ORDER_CREATED"), ("Заказ", "ITEM_STATUS_CHANGED"),
        ("Заказ", "PAYMENT_CONFIRMED"), ("Аудит", "PAYMENT_CONFIRMED"),
    ]
    assert context["payment_recorded_at"] == order.events.get(event_type=OrderEventType.PAYMENT_CONFIRMED).created_at
    assert context["payment_recorded_at"] != order.paid_at
    body = response.content.decode()
    for value in ("Прежнее название", "124,45 ₽", "248,90 ₽", "CARD_EXTERNAL", str(order.payment_operation_id)):
        assert value in body
    assert "Готовится → Готов" in body
    for value in (
        "Текущее название", "internal-payment-reference", "internal-device-hash", "internal-create-hash",
        "internal-event-value", order.payment_request_hash, "PRIVATE_OTHER_ENTITY", "<script>alert(1)</script>",
    ):
        assert value not in body


def test_order_detail_is_read_only_and_handles_missing_orders(admin_client, order_with_history):
    order = order_with_history
    detail = reverse("panel:order", args=[order.pk])
    index = reverse("panel:orders")
    with CaptureQueriesContext(connection) as queries:
        assert admin_client.get(detail).status_code == 200
        assert admin_client.head(detail).status_code == 200
        assert admin_client.post(detail, {"cooking_status": "CANCELLED"}).status_code == 405
        assert admin_client.post(index, {"payment_status": "UNPAID"}).status_code == 405
    assert not any(query["sql"].lstrip().split()[0].upper() in {"INSERT", "UPDATE", "DELETE"} for query in queries)
    assert admin_client.get(reverse("panel:order", args=[uuid4()])).status_code == 404
    order.refresh_from_db()
    assert order.cooking_status == CookingStatus.IN_PROGRESS and order.payment_status == PaymentStatus.PAID
