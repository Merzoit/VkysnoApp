from __future__ import annotations

import hashlib
import hmac
import secrets
import uuid

from django.conf import settings
from django.db import models
from django.utils import timezone

from apps.accounts.models import Role, RoleCode
from apps.kitchen.models import KitchenStation


class DeviceType(models.TextChoices):
    OPERATOR = "OPERATOR", "Operator tablet"
    KITCHEN = "KITCHEN", "Kitchen tablet"


def hash_secret(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def generate_pairing_code() -> str:
    # Format AB12-CD34
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    raw = "".join(secrets.choice(alphabet) for _ in range(8))
    return f"{raw[:4]}-{raw[4:]}"


def generate_device_token() -> str:
    return secrets.token_urlsafe(32)


class Device(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    name = models.CharField(max_length=128)
    device_type = models.CharField(max_length=32, choices=DeviceType.choices)
    role = models.ForeignKey(Role, on_delete=models.PROTECT, related_name="devices")
    kitchen_station = models.ForeignKey(
        KitchenStation,
        on_delete=models.PROTECT,
        null=True,
        blank=True,
        related_name="devices",
    )
    auth_token_hash = models.CharField(max_length=64)
    token_revoked_at = models.DateTimeField(null=True, blank=True)
    is_active = models.BooleanField(default=True)
    last_seen_at = models.DateTimeField(null=True, blank=True)
    registered_at = models.DateTimeField(auto_now_add=True)
    app_version = models.CharField(max_length=64, blank=True)
    meta = models.JSONField(default=dict, blank=True)

    class Meta:
        ordering = ["registered_at"]

    def __str__(self) -> str:
        return f"{self.name} ({self.device_type})"

    def clean(self):
        from django.core.exceptions import ValidationError

        if self.device_type == DeviceType.KITCHEN and self.kitchen_station_id is None:
            raise ValidationError({"kitchen_station": "Kitchen devices require a station."})

    @property
    def is_token_valid(self) -> bool:
        return self.is_active and self.token_revoked_at is None

    def verify_token(self, raw_token: str) -> bool:
        if not self.is_token_valid or not raw_token:
            return False
        return hmac.compare_digest(self.auth_token_hash, hash_secret(raw_token))

    def revoke_token(self) -> None:
        self.token_revoked_at = timezone.now()
        self.is_active = False
        self.save(update_fields=["token_revoked_at", "is_active"])


class DevicePairingCode(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    code_hash = models.CharField(max_length=64, unique=True)
    device_type = models.CharField(max_length=32, choices=DeviceType.choices)
    kitchen_station = models.ForeignKey(
        KitchenStation,
        on_delete=models.PROTECT,
        null=True,
        blank=True,
        related_name="pairing_codes",
    )
    role = models.ForeignKey(Role, on_delete=models.PROTECT, related_name="pairing_codes")
    expires_at = models.DateTimeField()
    used_at = models.DateTimeField(null=True, blank=True)
    used_by_device = models.ForeignKey(
        Device,
        on_delete=models.SET_NULL,
        null=True,
        blank=True,
        related_name="pairing_code_used",
    )
    created_by = models.ForeignKey(
        settings.AUTH_USER_MODEL,
        on_delete=models.PROTECT,
        related_name="created_pairing_codes",
    )
    created_at = models.DateTimeField(auto_now_add=True)
    is_revoked = models.BooleanField(default=False)
    name_hint = models.CharField(max_length=128, blank=True)

    class Meta:
        ordering = ["-created_at"]

    def __str__(self) -> str:
        return f"PairingCode<{self.device_type}>"

    @property
    def is_usable(self) -> bool:
        if self.is_revoked or self.used_at is not None:
            return False
        return timezone.now() < self.expires_at

    @staticmethod
    def resolve_role(device_type: str) -> Role:
        code = RoleCode.OPERATOR if device_type == DeviceType.OPERATOR else RoleCode.KITCHEN
        return Role.objects.get(code=code)
