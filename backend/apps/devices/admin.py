from __future__ import annotations

from django import forms
from django.contrib import admin, messages

from apps.devices.models import Device, DevicePairingCode, DeviceType
from apps.devices.services.pairing import PairingCodeCreateError, create_pairing_code


@admin.register(Device)
class DeviceAdmin(admin.ModelAdmin):
    list_display = (
        "name",
        "device_type",
        "role",
        "kitchen_station",
        "is_active",
        "registered_at",
        "last_seen_at",
    )
    list_filter = ("device_type", "is_active")
    search_fields = ("name", "id")
    readonly_fields = ("auth_token_hash", "registered_at", "token_revoked_at")


class DevicePairingCodeAdminForm(forms.ModelForm):
    ttl_minutes = forms.IntegerField(
        min_value=1,
        max_value=24 * 60,
        initial=30,
        required=False,
        help_text="Code lifetime in minutes (1–1440). Used only when creating a new code.",
    )

    class Meta:
        model = DevicePairingCode
        fields = (
            "device_type",
            "kitchen_station",
            "name_hint",
            "is_revoked",
        )

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        # UUID PK gets a default before save — use _state.adding, not pk.
        creating = self.instance._state.adding
        if creating:
            self.fields["ttl_minutes"].required = True
            self.fields["ttl_minutes"].initial = 30
            self.fields.pop("is_revoked", None)
        else:
            self.fields["ttl_minutes"].disabled = True
            self.fields["ttl_minutes"].required = False

    def clean(self):
        cleaned = super().clean()
        if not self.instance._state.adding:
            return cleaned
        device_type = cleaned.get("device_type")
        station = cleaned.get("kitchen_station")
        if device_type == DeviceType.KITCHEN and station is None:
            self.add_error("kitchen_station", "Required for KITCHEN devices.")
        elif device_type == DeviceType.KITCHEN and station is not None and not station.is_active:
            self.add_error("kitchen_station", "Unknown or inactive station.")
        elif device_type == DeviceType.OPERATOR:
            cleaned["kitchen_station"] = None
        return cleaned


@admin.register(DevicePairingCode)
class DevicePairingCodeAdmin(admin.ModelAdmin):
    form = DevicePairingCodeAdminForm
    list_display = (
        "id",
        "device_type",
        "kitchen_station",
        "expires_at",
        "used_at",
        "is_revoked",
        "created_by",
    )
    list_filter = ("device_type", "is_revoked")
    readonly_fields = (
        "code_hash",
        "role",
        "expires_at",
        "used_at",
        "used_by_device",
        "created_by",
        "created_at",
    )

    def get_fields(self, request, obj=None):
        if obj is None:
            return (
                "device_type",
                "kitchen_station",
                "name_hint",
                "ttl_minutes",
            )
        return (
            "device_type",
            "kitchen_station",
            "role",
            "code_hash",
            "expires_at",
            "used_at",
            "used_by_device",
            "created_by",
            "created_at",
            "is_revoked",
            "name_hint",
        )

    def get_readonly_fields(self, request, obj=None):
        if obj is None:
            return ()
        return self.readonly_fields + ("device_type", "kitchen_station", "name_hint")

    def save_model(self, request, obj, form, change):
        if change:
            super().save_model(request, obj, form, change)
            return

        try:
            result = create_pairing_code(
                device_type=form.cleaned_data["device_type"],
                created_by=request.user,
                ttl_minutes=int(form.cleaned_data["ttl_minutes"]),
                name_hint=form.cleaned_data.get("name_hint") or "",
                kitchen_station=form.cleaned_data.get("kitchen_station"),
            )
        except PairingCodeCreateError as exc:
            form.add_error(None, exc)
            raise

        obj.pk = result.pairing.pk
        obj.id = result.pairing.id
        for field in result.pairing._meta.fields:
            setattr(obj, field.name, getattr(result.pairing, field.name))

        # One-time plaintext for this admin response only — never persisted.
        messages.success(
            request,
            (
                "Pairing code created. Show this code to the device operator once: "
                f"{result.raw_code}. It will not be shown again."
            ),
        )
