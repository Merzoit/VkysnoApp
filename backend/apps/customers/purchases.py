from apps.orders.models import CookingStatus, PaymentStatus


def paid_purchases(orders):
    return orders.filter(payment_status=PaymentStatus.PAID).exclude(cooking_status=CookingStatus.CANCELLED)
