from __future__ import annotations

from dataclasses import dataclass
from datetime import timedelta

from django.contrib.auth.models import AbstractBaseUser
from django.core.exceptions import ValidationError
from django.utils import timezone

from apps.devices.models import DevicePairingCode, DeviceType, generate_pairing_code, hash_secret
from apps.kitchen.models import KitchenStation


class PairingCodeCreateError(ValidationError):
    """Raised when pairing-code creation input is invalid."""


@dataclass(frozen=True)
class PairingCodeCreateResult:
    pairing: DevicePairingCode
    raw_code: str


def resolve_kitchen_station(
    device_type: str,
    kitchen_station: KitchenStation | None = None,
    kitchen_station_code: str | None = None,
) -> KitchenStation | None:
    """Validate and resolve kitchen station for KITCHEN pairing codes."""
    if device_type == DeviceType.KITCHEN:
        if kitchen_station is not None:
            if not kitchen_station.is_active:
                raise PairingCodeCreateError(
                    {"kitchen_station": "Unknown or inactive station."}
                )
            return kitchen_station
        code = (kitchen_station_code or "").strip()
        if not code:
            raise PairingCodeCreateError(
                {"kitchen_station": "Required for KITCHEN devices."}
            )
        try:
            return KitchenStation.objects.get(code=code, is_active=True)
        except KitchenStation.DoesNotExist as exc:
            raise PairingCodeCreateError(
                {"kitchen_station": "Unknown or inactive station."}
            ) from exc
    return None


def create_pairing_code(
    *,
    device_type: str,
    created_by: AbstractBaseUser,
    ttl_minutes: int = 30,
    name_hint: str = "",
    kitchen_station: KitchenStation | None = None,
    kitchen_station_code: str | None = None,
) -> PairingCodeCreateResult:
    """
    Create a pairing code with a cryptographically strong plaintext shown once.

    Persists only SHA-256(code_hash). Never stores plaintext in the database.
    Role is always derived from device_type on the server.
    """
    if ttl_minutes < 1 or ttl_minutes > 24 * 60:
        raise PairingCodeCreateError({"ttl_minutes": "Must be between 1 and 1440."})

    station = resolve_kitchen_station(
        device_type=device_type,
        kitchen_station=kitchen_station,
        kitchen_station_code=kitchen_station_code,
    )
    raw_code = generate_pairing_code()
    code_hash = hash_secret(raw_code)
    if not code_hash:
        raise PairingCodeCreateError({"code_hash": "Failed to generate code hash."})

    pairing = DevicePairingCode.objects.create(
        code_hash=code_hash,
        device_type=device_type,
        kitchen_station=station,
        role=DevicePairingCode.resolve_role(device_type),
        expires_at=timezone.now() + timedelta(minutes=ttl_minutes),
        created_by=created_by,
        name_hint=name_hint or "",
    )
    return PairingCodeCreateResult(pairing=pairing, raw_code=raw_code)
