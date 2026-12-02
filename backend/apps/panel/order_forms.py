from datetime import datetime, time
from uuid import UUID

from django import forms
from django.utils import timezone

from apps.orders.models import CookingStatus, PaymentStatus

COOKING_LABELS = {
    CookingStatus.NEW: "Новый", CookingStatus.IN_PROGRESS: "Готовится",
    CookingStatus.READY: "Готов", CookingStatus.CANCELLED: "Отменён",
}
PAYMENT_LABELS = {PaymentStatus.UNPAID: "Не оплачен", PaymentStatus.PAID: "Оплачен"}


class OrderFilter(forms.Form):
    q = forms.CharField(label="Номер или UUID", max_length=36, required=False)
    cooking = forms.ChoiceField(label="Статус заказа", choices=[("", "Все"), *COOKING_LABELS.items()], required=False)
    payment = forms.ChoiceField(label="Статус оплаты", choices=[("", "Все"), *PAYMENT_LABELS.items()], required=False)
    date_from = forms.DateField(label="Создан с", widget=forms.DateInput(attrs={"type": "date"}, format="%Y-%m-%d"), required=False)
    date_to = forms.DateField(label="Создан по", widget=forms.DateInput(attrs={"type": "date"}, format="%Y-%m-%d"), required=False)
    method = forms.CharField(label="Способ оплаты", max_length=64, required=False)
    device = forms.CharField(label="Название устройства", max_length=128, required=False)
    employee = forms.CharField(label="Логин сотрудника", max_length=150, required=False)
    sort = forms.ChoiceField(
        label="Сортировка", choices=(("", "Сначала новые"), ("oldest", "Сначала старые")), required=False,
    )

    def clean(self):
        data = super().clean()
        start, end = data.get("date_from"), data.get("date_to")
        if start and end and start > end:
            self.add_error("date_to", "Конечная дата должна быть не раньше начальной.")
        return data

    def apply(self, orders):
        if not self.is_valid():
            return orders.none()
        data = self.cleaned_data
        query = data["q"]
        if query:
            number = query.removeprefix("#")
            if number.isascii() and number.isdecimal() and int(number) <= 2**63 - 1:
                orders = orders.filter(number=int(number))
            else:
                try:
                    orders = orders.filter(pk=UUID(query))
                except ValueError:
                    return orders.none()
        for field, lookup in (
            ("cooking", "cooking_status"), ("payment", "payment_status"),
            ("method", "payment_method__iexact"), ("device", "created_by_device__name__icontains"),
            ("employee", "created_by_user__username__icontains"),
        ):
            if data[field]:
                orders = orders.filter(**{lookup: data[field]})
        if data["date_from"]:
            orders = orders.filter(created_at__gte=timezone.make_aware(datetime.combine(data["date_from"], time.min)))
        if data["date_to"]:
            orders = orders.filter(created_at__lte=timezone.make_aware(datetime.combine(data["date_to"], time.max)))
        return orders.order_by("created_at", "number") if data["sort"] == "oldest" else orders.order_by("-created_at", "-number")
