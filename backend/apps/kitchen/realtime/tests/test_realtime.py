from __future__ import annotations

import asyncio
import uuid
from unittest.mock import patch

import pytest
from asgiref.sync import async_to_sync
from channels.layers import get_channel_layer
from channels.testing import WebsocketCommunicator
from django.contrib.auth import get_user_model
from django.db import transaction

from apps.accounts.models import Role, RoleCode
from apps.devices.models import Device, DeviceType, hash_secret
from apps.kitchen.models import KitchenStation
from apps.kitchen.realtime.events import (
    TYPE_CONNECTION_READY,
    TYPE_ERROR,
    TYPE_ITEMS_CREATED,
    TYPE_ITEM_STATUS_CHANGED,
    TYPE_PONG,
    station_group_name,
)
from apps.kitchen.realtime.publisher import KitchenRealtimePublisher
from apps.kitchen.services.status import KitchenStatusService
from apps.menu.models import MenuCategory, Product
from apps.orders.models import OrderEvent, OrderEventType, OrderItem, OrderItemStatus
from apps.orders.services.processing import OrderProcessingService, build_create_command
from config.asgi import application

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
    return {
        "hot": Product.objects.create(
            category=category,
            name="Burger",
            price=50000,
            kitchen_station=stations["HOT"],
            version=1,
        ),
        "cold": Product.objects.create(
            category=category,
            name="Salad",
            price=20000,
            kitchen_station=stations["COLD"],
            version=1,
        ),
    }


def _kitchen_device(stations, *, token="ws-token", code="HOT", active=True, role_code=RoleCode.KITCHEN):
    role, _ = Role.objects.get_or_create(code=role_code, defaults={"name": role_code})
    return Device.objects.create(
        name=f"ws-{code}",
        device_type=DeviceType.KITCHEN if role_code == RoleCode.KITCHEN else DeviceType.OPERATOR,
        role=role,
        auth_token_hash=hash_secret(token),
        kitchen_station=stations[code] if code else None,
        is_active=active,
    )


def _ws_headers(device, token: str, *, origin: str = "http://localhost"):
    return [
        (b"origin", origin.encode()),
        (b"x-device-id", str(device.id).encode()),
        (b"x-device-token", token.encode()),
    ]


async def _connect(device, token="ws-token", **kwargs):
    communicator = WebsocketCommunicator(
        application,
        "/ws/v1/kitchen/",
        headers=_ws_headers(device, token, **kwargs),
    )
    connected, _ = await communicator.connect()
    return communicator, connected


def _run(coro):
    return asyncio.run(coro)


@pytest.mark.django_db(transaction=True)
def test_websocket_auth_success(stations):
    device = _kitchen_device(stations)

    async def scenario():
        communicator, connected = await _connect(device)
        assert connected
        ready = await communicator.receive_json_from()
        assert ready["type"] == TYPE_CONNECTION_READY
        assert ready["data"]["device_id"] == str(device.id)
        assert ready["data"]["station_id"] == str(stations["HOT"].id)
        await communicator.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_websocket_rejects_bad_token(stations):
    device = _kitchen_device(stations)

    async def scenario():
        communicator, connected = await _connect(device, token="wrong")
        assert connected is False
        await communicator.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_websocket_rejects_inactive_device(stations):
    device = _kitchen_device(stations, active=False)

    async def scenario():
        communicator, connected = await _connect(device)
        assert connected is False
        await communicator.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_websocket_rejects_device_without_station(stations):
    role, _ = Role.objects.get_or_create(code=RoleCode.KITCHEN, defaults={"name": "Kitchen"})
    device = Device.objects.create(
        name="no-station",
        device_type=DeviceType.KITCHEN,
        role=role,
        auth_token_hash=hash_secret("ws-token"),
        kitchen_station=stations["HOT"],
    )
    Device.objects.filter(pk=device.pk).update(kitchen_station=None)

    async def scenario():
        communicator, connected = await _connect(device)
        assert connected is False
        await communicator.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_websocket_rejects_operator_device(stations):
    device = _kitchen_device(stations, role_code=RoleCode.OPERATOR, code="HOT")
    # OPERATOR role device even with station
    Device.objects.filter(pk=device.pk).update(device_type=DeviceType.OPERATOR)

    async def scenario():
        communicator, connected = await _connect(device)
        assert connected is False
        await communicator.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_websocket_rejects_query_token(stations):
    device = _kitchen_device(stations)

    async def scenario():
        communicator = WebsocketCommunicator(
            application,
            f"/ws/v1/kitchen/?device_token=ws-token&device_id={device.id}",
            headers=[(b"origin", b"http://localhost")],
        )
        connected, _ = await communicator.connect()
        assert connected is False
        await communicator.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_websocket_rejects_bad_origin(stations):
    device = _kitchen_device(stations)

    async def scenario():
        communicator, connected = await _connect(
            device, origin="http://evil.example"
        )
        assert connected is False
        await communicator.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_ping_pong_and_unknown_message(stations):
    device = _kitchen_device(stations)

    async def scenario():
        communicator, connected = await _connect(device)
        assert connected
        await communicator.receive_json_from()  # ready
        await communicator.send_json_to({"type": "ping"})
        pong = await communicator.receive_json_from()
        assert pong["type"] == TYPE_PONG
        await communicator.send_json_to({"type": "item.status.set", "status": "READY"})
        err = await communicator.receive_json_from()
        assert err["type"] == TYPE_ERROR
        assert err["data"]["code"] == "unknown_message_type"
        await communicator.send_to(text_data="{not-json")
        bad = await communicator.receive_json_from()
        assert bad["data"]["code"] == "invalid_json"
        await communicator.disconnect()

    _run(scenario())


def _create_order(catalog, *, products):
    role, _ = Role.objects.get_or_create(
        code=RoleCode.OPERATOR, defaults={"name": "Operator"}
    )
    user = User.objects.create_user(
        username=f"op-{uuid.uuid4().hex[:6]}", password="x", role=role
    )
    device = Device.objects.create(
        name="op-dev",
        device_type=DeviceType.OPERATOR,
        role=role,
        auth_token_hash=hash_secret("op"),
    )
    items = []
    for product in products:
        items.append(
            {
                "id": str(uuid.uuid4()),
                "product_id": str(product.id),
                "quantity": 1,
                "comment": "",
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
        "operation_id": str(uuid.uuid4()),
        "id": str(uuid.uuid4()),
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


@pytest.mark.django_db(transaction=True)
def test_items_created_routed_by_station(catalog, stations):
    layer = get_channel_layer()
    hot_ch = async_to_sync(layer.new_channel)()
    cold_ch = async_to_sync(layer.new_channel)()
    async_to_sync(layer.group_add)(station_group_name(stations["HOT"].id), hot_ch)
    async_to_sync(layer.group_add)(station_group_name(stations["COLD"].id), cold_ch)

    order = _create_order(catalog, products=[catalog["hot"], catalog["cold"]])

    hot_msg = async_to_sync(layer.receive)(hot_ch)
    cold_msg = async_to_sync(layer.receive)(cold_ch)
    assert hot_msg["message"]["type"] == TYPE_ITEMS_CREATED
    assert cold_msg["message"]["type"] == TYPE_ITEMS_CREATED
    assert hot_msg["message"]["data"]["order_id"] == str(order.id)
    assert {i["product_name"] for i in hot_msg["message"]["data"]["items"]} == {"Burger"}
    assert {i["product_name"] for i in cold_msg["message"]["data"]["items"]} == {"Salad"}
    assert "total" not in hot_msg["message"]["data"]
    assert "payment" not in str(hot_msg["message"]).lower()


@pytest.mark.django_db(transaction=True)
def test_status_changed_event_and_noop_silent(catalog, stations):
    layer = get_channel_layer()
    hot_ch = async_to_sync(layer.new_channel)()
    async_to_sync(layer.group_add)(station_group_name(stations["HOT"].id), hot_ch)

    order = _create_order(catalog, products=[catalog["hot"]])
    # drain created event
    async_to_sync(layer.receive)(hot_ch)

    role_k, _ = Role.objects.get_or_create(code=RoleCode.KITCHEN, defaults={"name": "Kitchen"})
    kit_user = User.objects.create_user(username="kit-rt", password="x", role=role_k)
    kit_device = _kitchen_device(stations, token="kit-rt")
    item = OrderItem.objects.get(order=order)

    KitchenStatusService().update_status(
        item.id,
        status=OrderItemStatus.PREPARING,
        operation_id=uuid.uuid4(),
        user=kit_user,
        device=kit_device,
    )
    status_msg = async_to_sync(layer.receive)(hot_ch)
    assert status_msg["message"]["type"] == TYPE_ITEM_STATUS_CHANGED
    assert status_msg["message"]["data"]["status"] == "PREPARING"
    assert status_msg["message"]["data"]["item_id"] == str(item.id)

    events_before = OrderEvent.objects.filter(
        event_type=OrderEventType.ITEM_STATUS_CHANGED
    ).count()
    KitchenStatusService().update_status(
        item.id,
        status=OrderItemStatus.PREPARING,
        operation_id=uuid.uuid4(),
        user=kit_user,
        device=kit_device,
    )
    assert (
        OrderEvent.objects.filter(event_type=OrderEventType.ITEM_STATUS_CHANGED).count()
        == events_before
    )
    # no new channel message for noop — receive would block; use short timeout via asyncio
    async def no_message():
        try:
            await asyncio.wait_for(layer.receive(hot_ch), timeout=0.2)
            return True
        except asyncio.TimeoutError:
            return False

    assert _run(no_message()) is False


@pytest.mark.django_db(transaction=True)
def test_rollback_does_not_publish(catalog, stations):
    layer = get_channel_layer()
    hot_ch = async_to_sync(layer.new_channel)()
    async_to_sync(layer.group_add)(station_group_name(stations["HOT"].id), hot_ch)

    with pytest.raises(RuntimeError):
        with transaction.atomic():
            order = _create_order(catalog, products=[catalog["hot"]])
            KitchenRealtimePublisher().schedule_items_created(
                order, list(order.items.all())
            )
            raise RuntimeError("force rollback")

    async def no_message():
        try:
            await asyncio.wait_for(layer.receive(hot_ch), timeout=0.3)
            return True
        except asyncio.TimeoutError:
            return False

    assert _run(no_message()) is False
    assert OrderItem.objects.count() == 0


@pytest.mark.django_db(transaction=True)
def test_redis_failure_does_not_break_create(catalog, stations):
    with patch("apps.kitchen.realtime.publisher.get_channel_layer", return_value=None):
        order = _create_order(catalog, products=[catalog["hot"]])
        assert order.id is not None
        assert OrderItem.objects.filter(order=order).count() == 1


@pytest.mark.django_db(transaction=True)
def test_get_channel_layer_exception_does_not_break_business(catalog, stations):
    role_k, _ = Role.objects.get_or_create(code=RoleCode.KITCHEN, defaults={"name": "Kitchen"})
    kit_user = User.objects.create_user(username="kit-ch", password="x", role=role_k)
    kit_device = _kitchen_device(stations, token="kit-ch")

    with patch(
        "apps.kitchen.realtime.publisher.get_channel_layer",
        side_effect=RuntimeError("channel layer boom"),
    ):
        order = _create_order(catalog, products=[catalog["hot"]])
        assert order.id is not None
        item = OrderItem.objects.get(order=order)
        updated = KitchenStatusService().update_status(
            item.id,
            status=OrderItemStatus.PREPARING,
            operation_id=uuid.uuid4(),
            user=kit_user,
            device=kit_device,
        )
        assert updated.status == OrderItemStatus.PREPARING

        # on_commit callback path must swallow get_channel_layer failures.
        raised = False
        try:
            KitchenRealtimePublisher()._safe_group_send(
                station_group_name(stations["HOT"].id),
                {"type": TYPE_ITEM_STATUS_CHANGED, "data": {}},
            )
        except Exception:  # noqa: BLE001
            raised = True
        assert raised is False


@pytest.mark.django_db(transaction=True)
def test_websocket_rejects_inactive_station(stations):
    device = _kitchen_device(stations)
    stations["HOT"].is_active = False
    stations["HOT"].save(update_fields=["is_active"])

    async def scenario():
        communicator, connected = await _connect(device)
        assert connected is False
        await communicator.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_status_event_skipped_for_inactive_station(catalog, stations):
    layer = get_channel_layer()
    hot_ch = async_to_sync(layer.new_channel)()
    async_to_sync(layer.group_add)(station_group_name(stations["HOT"].id), hot_ch)

    order = _create_order(catalog, products=[catalog["hot"]])
    async_to_sync(layer.receive)(hot_ch)  # created

    item = OrderItem.objects.select_related("kitchen_station").get(order=order)
    stations["HOT"].is_active = False
    stations["HOT"].save(update_fields=["is_active"])
    item.kitchen_station.refresh_from_db()

    role_k, _ = Role.objects.get_or_create(code=RoleCode.KITCHEN, defaults={"name": "Kitchen"})
    kit_user = User.objects.create_user(username="kit-inact", password="x", role=role_k)
    kit_device = _kitchen_device(stations, token="kit-inact")

    KitchenStatusService().update_status(
        item.id,
        status=OrderItemStatus.PREPARING,
        operation_id=uuid.uuid4(),
        user=kit_user,
        device=kit_device,
    )
    item.refresh_from_db()
    assert item.status == OrderItemStatus.PREPARING

    async def no_message():
        try:
            await asyncio.wait_for(layer.receive(hot_ch), timeout=0.3)
            return True
        except asyncio.TimeoutError:
            return False

    assert _run(no_message()) is False


@pytest.mark.django_db(transaction=True)
def test_incoming_rate_limit_ping_and_unknown(stations):
    from apps.kitchen.realtime import events as rt_events

    device = _kitchen_device(stations)

    async def scenario():
        communicator, connected = await _connect(device)
        assert connected
        await communicator.receive_json_from()  # ready

        # Within limit: pings succeed.
        for _ in range(rt_events.INCOMING_RATE_LIMIT_COUNT - 1):
            await communicator.send_json_to({"type": "ping"})
            pong = await communicator.receive_json_from()
            assert pong["type"] == TYPE_PONG

        # Fill the window then trip rate limit.
        await communicator.send_json_to({"type": "ping"})
        await communicator.receive_json_from()  # either pong or may already be at limit
        # Force remaining slots then exceed.
        for _ in range(rt_events.INCOMING_RATE_LIMIT_COUNT + 2):
            await communicator.send_json_to({"type": "ping"})
            msg = await communicator.receive_json_from()
            if msg.get("type") == TYPE_ERROR:
                assert msg["data"]["code"] == "rate_limited"
                break
        else:
            raise AssertionError("expected rate_limited error for ping flood")

        await communicator.disconnect()

        # Fresh connection: unknown-message flood also rate-limits.
        communicator2, connected2 = await _connect(device)
        assert connected2
        await communicator2.receive_json_from()
        saw_limit = False
        for _ in range(rt_events.INCOMING_RATE_LIMIT_COUNT + 3):
            await communicator2.send_json_to({"type": "nope"})
            msg = await communicator2.receive_json_from()
            if msg.get("type") == TYPE_ERROR and msg["data"]["code"] == "rate_limited":
                saw_limit = True
                break
            assert msg["data"]["code"] == "unknown_message_type"
        assert saw_limit

        # After waiting for window, normal ping works again.
        await asyncio.sleep(rt_events.INCOMING_RATE_WINDOW_SECONDS + 0.05)
        await communicator2.send_json_to({"type": "ping"})
        pong = await communicator2.receive_json_from()
        assert pong["type"] == TYPE_PONG
        await communicator2.disconnect()

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_rate_limit_closes_after_consecutive_violations(stations):
    """
    After the inbound window is full, consecutive rate-limit hits close with 4429.

    time.monotonic is frozen so the sliding window cannot expire mid-test.
    """
    from apps.kitchen.realtime import events as rt_events

    device = _kitchen_device(stations)
    frozen_now = 10_000.0

    async def scenario():
        with patch(
            "apps.kitchen.realtime.consumers.time.monotonic",
            return_value=frozen_now,
        ):
            communicator, connected = await _connect(device)
            assert connected
            await communicator.receive_json_from()  # connection.ready

            for _ in range(rt_events.INCOMING_RATE_LIMIT_COUNT):
                await communicator.send_json_to({"type": "ping"})
                msg = await communicator.receive_json_from()
                assert msg["type"] == TYPE_PONG

            for _ in range(rt_events.INCOMING_RATE_LIMIT_CLOSE_AFTER - 1):
                await communicator.send_json_to({"type": "ping"})
                msg = await communicator.receive_json_from()
                assert msg["type"] == TYPE_ERROR
                assert msg["data"]["code"] == "rate_limited"

            await communicator.send_json_to({"type": "ping"})
            close_event = await asyncio.wait_for(communicator.receive_output(), timeout=2)
            assert close_event["type"] == "websocket.close"
            assert close_event["code"] == 4429

    _run(scenario())


@pytest.mark.django_db(transaction=True)
def test_websocket_receives_status_event(catalog, stations):
    from channels.db import database_sync_to_async

    device = _kitchen_device(stations)
    order = _create_order(catalog, products=[catalog["hot"]])
    item = OrderItem.objects.get(order=order)
    role_k, _ = Role.objects.get_or_create(code=RoleCode.KITCHEN, defaults={"name": "Kitchen"})
    kit_user = User.objects.create_user(username="kit-ws", password="x", role=role_k)

    async def scenario():
        communicator, connected = await _connect(device)
        assert connected
        await communicator.receive_json_from()  # ready

        def do_update():
            KitchenStatusService().update_status(
                item.id,
                status=OrderItemStatus.PREPARING,
                operation_id=uuid.uuid4(),
                user=kit_user,
                device=device,
            )

        await database_sync_to_async(do_update)()
        await asyncio.sleep(0.05)
        msg = await communicator.receive_json_from()
        assert msg["type"] == TYPE_ITEM_STATUS_CHANGED
        assert msg["data"]["status"] == "PREPARING"
        await communicator.disconnect()

    _run(scenario())
