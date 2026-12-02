from datetime import datetime, time
from uuid import UUID

from django import forms
from django.core.exceptions import ValidationError
from django.db.models import Q
from django.utils import timezone

from apps.customers.models import CustomerSource, CustomerStatus, RequestStatus
from apps.customers.validation import normalize_phone, validate_birth_date


class DateRangeFilter(forms.Form):
    date_from = forms.DateField(label="Дата с", required=False, widget=forms.DateInput(attrs={"type": "date"}, format="%Y-%m-%d"))
    date_to = forms.DateField(label="Дата по", required=False, widget=forms.DateInput(attrs={"type": "date"}, format="%Y-%m-%d"))

    def clean(self):
        data = super().clean()
        if data.get("date_from") and data.get("date_to") and data["date_from"] > data["date_to"]:
            self.add_error("date_to", "Укажите дату не раньше начала периода.")
        return data

    def apply(self, rows):
        if not self.is_valid():
            return rows.none()
        if self.cleaned_data["status"]:
            rows = rows.filter(status=self.cleaned_data["status"])
        for field, lookup, boundary in (
            ("date_from", "created_at__gte", time.min), ("date_to", "created_at__lte", time.max),
        ):
            if self.cleaned_data[field]:
                rows = rows.filter(**{lookup: timezone.make_aware(datetime.combine(self.cleaned_data[field], boundary))})
        return rows


class CustomerFilter(DateRangeFilter):
    field_order = ("q", "status", "verified", "source", "date_from", "date_to", "sort")
    q = forms.CharField(label="Имя, телефон или UUID", max_length=256, required=False)
    status = forms.ChoiceField(label="Статус", choices=[("", "Все"), *CustomerStatus.choices], required=False)
    verified = forms.ChoiceField(
        label="Телефон", choices=(("", "Все"), ("yes", "Подтверждён"), ("no", "Не подтверждён")), required=False,
    )
    source = forms.ChoiceField(label="Источник", choices=[("", "Все"), *CustomerSource.choices], required=False)
    sort = forms.ChoiceField(
        label="Сортировка", choices=(("", "Сначала новые"), ("oldest", "Сначала старые")), required=False,
    )

    def apply(self, rows):
        rows = super().apply(rows)
        if not self.is_valid():
            return rows
        data = self.cleaned_data
        if data["verified"]:
            rows = rows.filter(phone_verified=data["verified"] == "yes")
        if data["source"]:
            rows = rows.filter(registration_source=data["source"])
        query = data["q"]
        if query:
            match = Q()
            for word in query.split():
                match &= Q(first_name__icontains=word) | Q(last_name__icontains=word)
            try:
                match |= Q(pk=UUID(query))
            except ValueError:
                pass
            try:
                match |= Q(phone=normalize_phone(query))
            except ValidationError:
                if query.isascii() and query.isdecimal():
                    match |= Q(phone__contains=query)
            rows = rows.filter(match)
        return rows.order_by("created_at", "pk") if data["sort"] == "oldest" else rows.order_by("-created_at", "-pk")


class DeletionFilter(DateRangeFilter):
    field_order = ("status", "date_from", "date_to")
    status = forms.ChoiceField(label="Статус", choices=[("", "Все"), *RequestStatus.choices], required=False)


class CustomerProfileForm(forms.Form):
    first_name = forms.CharField(label="Имя", max_length=128)
    last_name = forms.CharField(label="Фамилия", max_length=128, required=False)
    phone = forms.CharField(
        label="Телефон", max_length=40,
        help_text="После смены номера он останется неподтверждённым. Вход по новому номеру возможен после подтверждения.",
    )
    birth_date = forms.DateField(
        label="Дата рождения", widget=forms.DateInput(attrs={"type": "date"}, format="%Y-%m-%d"),
        validators=[validate_birth_date],
    )
    email = forms.EmailField(label="Электронная почта", required=False, max_length=254)

    def clean_phone(self):
        return normalize_phone(self.cleaned_data["phone"])


class ConfirmationForm(forms.Form):
    confirm = forms.BooleanField()


class BlockCustomerForm(ConfirmationForm):
    reason = forms.CharField(label="Причина", max_length=255)
    until = forms.DateTimeField(
        label="Заблокировать до", required=False,
        widget=forms.DateTimeInput(attrs={"type": "datetime-local"}, format="%Y-%m-%dT%H:%M"),
    )

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.fields["until"].label = f"Заблокировать до ({timezone.get_current_timezone_name()})"

    def clean_until(self):
        until = self.cleaned_data["until"]
        if until is not None and until <= timezone.now():
            raise forms.ValidationError("Окончание блокировки должно быть в будущем.")
        return until


class RotateCustomerForm(ConfirmationForm):
    version = forms.CharField(max_length=256)


class ReviewDeletionForm(ConfirmationForm):
    decision = forms.ChoiceField(choices=(("approve", "Одобрить"), ("reject", "Отклонить")))
    reason = forms.CharField(label="Причина отказа", max_length=255, required=False)

    def clean(self):
        data = super().clean()
        if data.get("decision") == "reject" and not data.get("reason"):
            self.add_error("reason", "Укажите причину отказа.")
        return data
