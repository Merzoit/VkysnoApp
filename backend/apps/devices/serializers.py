from __future__ import annotations

from datetime import timedelta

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

    def validate(self, attrs):
        code_hash = hash_secret(attrs["code"].strip().upper())
        try:
            pairing = DevicePairingCode.objects.select_related(
                "role", "kitchen_station"
            ).get(code_hash=code_hash)
        except DevicePairingCode.DoesNotExist as exc:
            raise serializers.ValidationError({"code": "Invalid pairing code."}) from exc
        if not pairing.is_usable:
            raise serializers.ValidationError({"code": "Pairing code is expired, used, or revoked."})
        attrs["pairing"] = pairing
        return attrs

    def create(self, validated_data):
        pairing: DevicePairingCode = validated_data["pairing"]
        raw_token = generate_device_token()
        device, _created = Device.objects.update_or_create(
            id=validated_data["device_id"],
            defaults={
                "name": validated_data["name"],
                "device_type": pairing.device_type,
                "role": pairing.role,
                "kitchen_station": pairing.kitchen_station,
                "auth_token_hash": hash_secret(raw_token),
                "token_revoked_at": None,
                "is_active": True,
                "app_version": validated_data.get("app_version") or "",
                "meta": validated_data.get("meta") or {},
            },
        )
        pairing.used_at = timezone.now()
        pairing.used_by_device = device
        pairing.save(update_fields=["used_at", "used_by_device"])
        device._raw_token = raw_token  # noqa: SLF001
        return device


class HeartbeatSerializer(serializers.Serializer):
    app_version = serializers.CharField(required=False, allow_blank=True, max_length=64)
