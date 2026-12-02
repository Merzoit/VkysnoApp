from django.db.models import Count
from django.shortcuts import get_object_or_404
from django.views.decorators.cache import never_cache
from django.views.decorators.http import require_safe

from apps.core.models import AuditLog
from apps.orders.models import Order, OrderEventType, OrderItem, OrderItemStatus, PaymentStatus

from .access import panel_admin_required
from .management_views import _page, _render
from .order_forms import OrderFilter

EVENT_LABELS = {
    OrderEventType.ORDER_CREATED: "Заказ создан",
    OrderEventType.ORDER_CANCELLED: "Заказ отменён",
    OrderEventType.PAYMENT_CONFIRMED: "Оплата подтверждена",
    OrderEventType.ITEM_STATUS_CHANGED: "Изменился статус кухонной задачи",
}


@never_cache
@require_safe
@panel_admin_required
def orders(request):
    filters = OrderFilter(request.GET)
    rows = Order.objects.select_related("created_by_device", "created_by_user").only(
        "number", "created_at", "total", "cooking_status", "payment_status",
        "created_by_device__name", "created_by_user__username",
    )
    page = _page(request, filters.apply(rows))
    counts = dict(
        OrderItem.objects.filter(order_id__in=[order.pk for order in page])
        .order_by().values_list("order_id").annotate(count=Count("pk"))
    )
    for order in page:
        order.item_count = counts.get(order.pk, 0)
    return _render(request, "orders", "Заказы", "orders", filters=filters, page=page)


@never_cache
@require_safe
@panel_admin_required
def order_detail(request, pk):
    order = get_object_or_404(
        Order.objects.select_related("created_by_user", "created_by_device", "payment_confirmed_by").only(
            "number", "created_at", "client_created_at", "updated_at", "source", "comment",
            "subtotal", "discount_total", "bonus_spent", "total", "cooking_status", "payment_status",
            "menu_version_snapshot", "payment_method", "paid_at", "payment_operation_id",
            "payment_confirmation_source", "created_by_user__username", "created_by_device__name",
            "customer",
            "payment_confirmed_by__username",
        ),
        pk=pk,
    )
    items = list(order.items.prefetch_related("kitchen_tasks"))
    tasks = []
    for item in items:
        item.line_total = item.unit_price_snapshot * item.quantity
        item_tasks = list(item.kitchen_tasks.all())
        item.station_codes = [task.kitchen_station_snapshot_code for task in item_tasks]
        if not item.station_codes and item.kitchen_station_snapshot_code:
            item.station_codes = [item.kitchen_station_snapshot_code]
        tasks.extend((item.product_name_snapshot, task) for task in item_tasks)
    history, payment_recorded_at = _order_history(order, items)
    return _render(
        request, "order_detail", f"Заказ №{order.number}", "orders",
        order=order, items=items, tasks=tasks, history=history,
        payment_recorded_at=payment_recorded_at, is_paid=order.payment_status == PaymentStatus.PAID,
    )


def _order_history(order, items):
    names = {str(item.pk): item.product_name_snapshot for item in items}
    station_codes = {code for item in items for code in item.station_codes}
    history = []
    payment_recorded_at = None
    records = order.events.select_related("actor_user", "actor_device").only(
        "created_at", "event_type", "payload", "actor_user__username", "actor_device__name",
    ).order_by("created_at", "pk")
    for event in records:
        details = {}
        if event.event_type == OrderEventType.ITEM_STATUS_CHANGED and isinstance(event.payload, dict):
            station = event.payload.get("station")
            previous = event.payload.get("from_status")
            current = event.payload.get("to_status")
            details = {
                "item": names.get(str(event.payload.get("order_item_id") or event.payload.get("item_id"))),
                "station": station if isinstance(station, str) and station in station_codes else None,
                "from_status": previous if previous in OrderItemStatus.values else None,
                "to_status": current if current in OrderItemStatus.values else None,
            }
        if event.event_type == OrderEventType.PAYMENT_CONFIRMED and payment_recorded_at is None:
            payment_recorded_at = event.created_at
        history.append({
            "created_at": event.created_at, "code": event.event_type, "source": "Заказ",
            "description": EVENT_LABELS.get(event.event_type, "Событие заказа"),
            "user": event.actor_user, "device": event.actor_device, "details": details,
        })
    audit = AuditLog.objects.filter(entity_type="order", entity_id=str(order.pk)).select_related(
        "actor_user", "device",
    ).only("created_at", "action", "actor_user__username", "device__name").order_by("created_at", "pk")
    for entry in audit:
        if entry.action == OrderEventType.PAYMENT_CONFIRMED and payment_recorded_at is None:
            payment_recorded_at = entry.created_at
        history.append({
            "created_at": entry.created_at, "code": entry.action, "source": "Аудит",
            "description": EVENT_LABELS.get(entry.action, "Запись журнала аудита"),
            "user": entry.actor_user, "device": entry.device,
        })
    history.sort(key=lambda event: event["created_at"])
    return history, payment_recorded_at
