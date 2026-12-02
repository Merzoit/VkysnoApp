from django import template

from apps.orders.models import OrderItemStatus
from apps.panel.order_forms import COOKING_LABELS, PAYMENT_LABELS

register = template.Library()
STATUS_LABELS = {**COOKING_LABELS, **PAYMENT_LABELS, OrderItemStatus.PREPARING: "Готовится"}


@register.filter
def order_status(value):
    return STATUS_LABELS.get(value, value or "—")


@register.filter
def rubles(kopecks):
    whole, fraction = divmod(kopecks, 100)
    grouped = f"{whole:,}".replace(",", " ")
    return f"{grouped},{fraction:02d} ₽"
