from __future__ import annotations

from django.db import transaction
from django.utils import timezone
from rest_framework import serializers

from apps.devices.models import (
    Device,
    DevicePairingCode,
    DeviceType,
    generate_device_token,
    hash_secret,
)
from apps.devices.pairing_diagnostics import log_pairing_rejected
from apps.devices.services.pairing import PairingCodeCreateError, create_pairing_code

# Do not distinguish invalid / expired / used in HTTP response — reduces code enumeration signal.
# Internal logs record the specific reason (never plaintext code).
PAIRING_CODE_ERROR = "Invalid or unavailable pairing code."
DEVICE_EXISTS_ERROR = "Device is already registered."


class DeviceSerializer(serializers.ModelSerializer):
    kitchen_station_code = serializers.CharField(
        source="kitchen_station.code", read_only=True, allow_null=True
    )
    role = serializers.CharField(source="role.code", read_only=True)

    class Meta:
        model = Device
        fields = (
            "id",
            "name",
            "device_type",
            "role",
            "kitchen_station_code",
            "is_active",
            "registered_at",
            "last_seen_at",
            "app_version",
            "token_revoked_at",
        )


class CreatePairingCodeSerializer(serializers.Serializer):
    device_type = serializers.ChoiceField(choices=DeviceType.choices)
    kitchen_station_code = serializers.CharField(required=False, allow_blank=True)
    name_hint = serializers.CharField(required=False, allow_blank=True, max_length=128)
    ttl_minutes = serializers.IntegerField(min_value=1, max_value=24 * 60, default=30)

    def validate(self, attrs):
        # Station resolution happens in create_pairing_code; keep field keys for API errors.
        device_type = attrs["device_type"]
        station_code = attrs.get("kitchen_station_code") or ""
        if device_type == DeviceType.KITCHEN and not station_code:
            raise serializers.ValidationError(
                {"kitchen_station_code": "Required for KITCHEN devices."}
            )
        if device_type != DeviceType.KITCHEN:
            attrs["kitchen_station_code"] = ""
        return attrs

    def create(self, validated_data):
        try:
            result = create_pairing_code(
                device_type=validated_data["device_type"],
                created_by=self.context["request"].user,
                ttl_minutes=validated_data["ttl_minutes"],
                name_hint=validated_data.get("name_hint") or "",
                kitchen_station_code=validated_data.get("kitchen_station_code") or None,
            )
        except PairingCodeCreateError as exc:
            messages = getattr(exc, "message_dict", None) or {"non_field_errors": exc.messages}
            # Map shared service key → API field name.
            if "kitchen_station" in messages:
                messages = {
                    **{k: v for k, v in messages.items() if k != "kitchen_station"},
                    "kitchen_station_code": messages["kitchen_station"],
                }
            raise serializers.ValidationError(messages) from exc
        pairing = result.pairing
        pairing._raw_code = result.raw_code  # noqa: SLF001 — one-time plaintext for response
        return pairing


class PairDeviceSerializer(serializers.Serializer):
    code = serializers.CharField()
    device_id = serializers.UUIDField()
    name = serializers.CharField(max_length=128)
    app_version = serializers.CharField(required=False, allow_blank=True, max_length=64)
    meta = serializers.DictField(required=False)

    def create(self, validated_data):
        # Hash immediately; never log plaintext code.
        code_hash = hash_secret(validated_data["code"].strip().upper())
        device_id = validated_data["device_id"]

        with transaction.atomic():
            if Device.objects.select_for_update().filter(id=device_id).exists():
                log_pairing_rejected(
                    stage="device_check",
                    reason="device_already_registered",
                    device_id=str(device_id),
                )
                raise serializers.ValidationError({"device_id": DEVICE_EXISTS_ERROR})

            try:
                # Lock only pairing row — select_related on nullable FKs breaks FOR UPDATE on Postgres.
                pairing = DevicePairingCode.objects.select_for_update().get(code_hash=code_hash)
            except DevicePairingCode.DoesNotExist as exc:
                log_pairing_rejected(
                    stage="code_lookup",
                    reason="code_not_found",
                    device_id=str(device_id),
                )
                raise serializers.ValidationError({"code": PAIRING_CODE_ERROR}) from exc

            if pairing.is_revoked:
                log_pairing_rejected(
                    stage="code_check",
                    reason="code_revoked",
                    pairing_id=str(pairing.id),
                    device_id=str(device_id),
                )
                raise serializers.ValidationError({"code": PAIRING_CODE_ERROR})

            if pairing.used_at is not None:
                log_pairing_rejected(
                    stage="code_check",
                    reason="code_already_used",
                    pairing_id=str(pairing.id),
                    device_id=str(device_id),
                )
                raise serializers.ValidationError({"code": PAIRING_CODE_ERROR})

            if timezone.now() >= pairing.expires_at:
                log_pairing_rejected(
                    stage="code_check",
                    reason="code_expired",
                    pairing_id=str(pairing.id),
                    device_id=str(device_id),
                    expires_at=pairing.expires_at.isoformat(),
                )
                raise serializers.ValidationError({"code": PAIRING_CODE_ERROR})

            raw_token = generate_device_token()
            device = Device.objects.create(
                id=device_id,
                name=validated_data["name"],
                device_type=pairing.device_type,
                role_id=pairing.role_id,
                kitchen_station_id=pairing.kitchen_station_id,
                auth_token_hash=hash_secret(raw_token),
                token_revoked_at=None,
                is_active=True,
                app_version=validated_data.get("app_version") or "",
                meta=validated_data.get("meta") or {},
            )
            pairing.used_at = timezone.now()
            pairing.used_by_device = device
            pairing.save(update_fields=["used_at", "used_by_device"])
            device._raw_token = raw_token  # noqa: SLF001
            return device


class HeartbeatSerializer(serializers.Serializer):
    app_version = serializers.CharField(required=False, allow_blank=True, max_length=64)
