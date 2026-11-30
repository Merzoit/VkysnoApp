from __future__ import annotations

from datetime import timedelta

from django.db import transaction
from django.utils import timezone
from rest_framework import serializers

from apps.devices.models import (
    Device,
    DevicePairingCode,
    DeviceType,
    generate_device_token,
    generate_pairing_code,
    hash_secret,
)
from apps.kitchen.models import KitchenStation

# Do not distinguish invalid / expired / used — reduces code enumeration signal.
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
        device_type = attrs["device_type"]
        station_code = attrs.get("kitchen_station_code") or ""
        if device_type == DeviceType.KITCHEN:
            if not station_code:
                raise serializers.ValidationError(
                    {"kitchen_station_code": "Required for KITCHEN devices."}
                )
            try:
                attrs["kitchen_station"] = KitchenStation.objects.get(
                    code=station_code, is_active=True
                )
            except KitchenStation.DoesNotExist as exc:
                raise serializers.ValidationError(
                    {"kitchen_station_code": "Unknown or inactive station."}
                ) from exc
        else:
            attrs["kitchen_station"] = None
        return attrs

    def create(self, validated_data):
        raw_code = generate_pairing_code()
        role = DevicePairingCode.resolve_role(validated_data["device_type"])
        pairing = DevicePairingCode.objects.create(
            code_hash=hash_secret(raw_code),
            device_type=validated_data["device_type"],
            kitchen_station=validated_data.get("kitchen_station"),
            role=role,
            expires_at=timezone.now() + timedelta(minutes=validated_data["ttl_minutes"]),
            created_by=self.context["request"].user,
            name_hint=validated_data.get("name_hint") or "",
        )
        pairing._raw_code = raw_code  # noqa: SLF001 — one-time plaintext for response
        return pairing


class PairDeviceSerializer(serializers.Serializer):
    code = serializers.CharField()
    device_id = serializers.UUIDField()
    name = serializers.CharField(max_length=128)
    app_version = serializers.CharField(required=False, allow_blank=True, max_length=64)
    meta = serializers.DictField(required=False)

    def create(self, validated_data):
        code_hash = hash_secret(validated_data["code"].strip().upper())
        device_id = validated_data["device_id"]

        with transaction.atomic():
            if Device.objects.select_for_update().filter(id=device_id).exists():
                raise serializers.ValidationError({"device_id": DEVICE_EXISTS_ERROR})

            try:
                # Lock only pairing row — select_related on nullable FKs breaks FOR UPDATE on Postgres.
                pairing = DevicePairingCode.objects.select_for_update().get(code_hash=code_hash)
            except DevicePairingCode.DoesNotExist as exc:
                raise serializers.ValidationError({"code": PAIRING_CODE_ERROR}) from exc

            if not pairing.is_usable:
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
