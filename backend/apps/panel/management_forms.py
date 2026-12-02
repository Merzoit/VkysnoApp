from uuid import UUID

from django import forms
from django.contrib.auth.forms import SetPasswordForm, UserCreationForm
from django.contrib.auth.hashers import check_password
from django.db.models import Q

from apps.accounts.models import Role, RoleCode, User
from apps.devices.models import DeviceType
from apps.devices.services.pairing import PairingCodeCreateError, resolve_kitchen_station
from apps.kitchen.models import KitchenStation

ACTIVITY = (("", "Все"), ("active", "Активные"), ("inactive", "Неактивные"))
ROLES = Role.objects.filter(code__in=RoleCode.values)
EMPLOYEE_FIELDS = ("first_name", "last_name", "full_name", "email", "role")
EMPLOYEE_LABELS = {
    "username": "Логин", "first_name": "Имя", "last_name": "Фамилия",
    "full_name": "Полное имя", "email": "Электронная почта", "role": "Роль",
    "is_active": "Активен",
}


class DirectoryFilter(forms.Form):
    q = forms.CharField(label="Поиск", max_length=255, required=False)
    role = forms.ChoiceField(label="Роль", choices=[("", "Все"), *RoleCode.choices], required=False)
    activity = forms.ChoiceField(label="Активность", choices=ACTIVITY, required=False)

    def filter_directory(self, queryset):
        if self.cleaned_data.get("role"):
            queryset = queryset.filter(role__code=self.cleaned_data["role"])
        if self.cleaned_data.get("activity"):
            queryset = queryset.filter(is_active=self.cleaned_data["activity"] == "active")
        return queryset


class DeviceFilter(DirectoryFilter):
    kind = forms.ChoiceField(label="Тип", choices=[("", "Все"), *DeviceType.choices], required=False)
    station = forms.ModelChoiceField(
        label="Станция", queryset=KitchenStation.objects.all(), empty_label="Все", required=False,
    )
    connection = forms.ChoiceField(
        label="Связь", choices=(("", "Все"), ("online", "На связи"), ("offline", "Не на связи")),
        required=False,
    )

    def apply(self, queryset):
        if not self.is_valid():
            return queryset
        queryset = self.filter_directory(queryset)
        if self.cleaned_data["kind"]:
            queryset = queryset.filter(device_type=self.cleaned_data["kind"])
        if self.cleaned_data["station"]:
            queryset = queryset.filter(kitchen_station=self.cleaned_data["station"])
        if self.cleaned_data["connection"]:
            queryset = queryset.filter(online=self.cleaned_data["connection"] == "online")
        query = self.cleaned_data["q"]
        if query:
            match = Q(name__icontains=query)
            try:
                match |= Q(pk=UUID(query))
            except ValueError:
                pass
            queryset = queryset.filter(match)
        return queryset


class EmployeeFilter(DirectoryFilter):
    def apply(self, queryset):
        if not self.is_valid():
            return queryset
        queryset = self.filter_directory(queryset)
        for word in self.cleaned_data["q"].split():
            queryset = queryset.filter(
                Q(username__icontains=word) | Q(email__icontains=word)
                | Q(first_name__icontains=word) | Q(last_name__icontains=word)
                | Q(full_name__icontains=word)
            )
        return queryset


class PairingForm(forms.Form):
    device_type = forms.ChoiceField(label="Тип устройства", choices=DeviceType.choices)
    kitchen_station = forms.ModelChoiceField(
        label="Кухонная станция", queryset=KitchenStation.objects.filter(is_active=True),
        required=False,
    )
    ttl_minutes = forms.IntegerField(label="Срок действия, мин", min_value=1, max_value=1440, initial=30)
    name_hint = forms.CharField(label="Подсказка к названию", max_length=128, required=False)
    request_id = forms.UUIDField(widget=forms.HiddenInput)

    def clean(self):
        cleaned = super().clean()
        if cleaned.get("device_type") and "kitchen_station" in cleaned:
            try:
                cleaned["kitchen_station"] = resolve_kitchen_station(
                    cleaned["device_type"], cleaned["kitchen_station"],
                )
            except PairingCodeCreateError:
                self.add_error("kitchen_station", "Выберите активную кухонную станцию.")
        return cleaned


class EmployeeCreateForm(UserCreationForm):
    role = forms.ModelChoiceField(label="Роль", queryset=ROLES)

    class Meta(UserCreationForm.Meta):
        model = User
        fields = ("username", *EMPLOYEE_FIELDS)
        labels = EMPLOYEE_LABELS


class EmployeeEditForm(forms.ModelForm):
    role = forms.ModelChoiceField(label="Роль", queryset=ROLES)

    class Meta:
        model = User
        fields = (*EMPLOYEE_FIELDS, "is_active")
        labels = EMPLOYEE_LABELS
        help_texts = {"is_active": "Снимите отметку, чтобы заблокировать вход сотрудника."}


class EmployeePasswordForm(SetPasswordForm):
    def clean(self):
        data = super().clean()
        password = data.get("new_password1")
        if password and check_password(password, self.user.password):
            self.add_error("new_password1", "Введите пароль, отличный от текущего.")
        return data
