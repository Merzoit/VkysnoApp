"""Safe structured logging for device pairing failures.

Never logs plaintext pairing codes, device tokens, JWTs, or full request bodies.
"""

from __future__ import annotations

import logging
from typing import Any

logger = logging.getLogger("apps.devices.pairing")


def safe_error_field_names(errors: Any) -> list[str]:
    """Extract only field names from DRF/serializer error dicts (never values)."""
    if isinstance(errors, dict):
        return sorted(str(k) for k in errors.keys())
    return ["non_field_errors"]


def log_pairing_rejected(*, stage: str, reason: str, **safe_ctx: Any) -> None:
    """Expected client/input rejection — WARNING, no secrets."""
    extras = " ".join(f"{k}={v}" for k, v in sorted(safe_ctx.items()) if v is not None)
    if extras:
        logger.warning("PAIRING_REJECTED stage=%s reason=%s %s", stage, reason, extras)
    else:
        logger.warning("PAIRING_REJECTED stage=%s reason=%s", stage, reason)


def log_pairing_unexpected(*, stage: str, **safe_ctx: Any) -> None:
    """Unexpected exception — ERROR with traceback (caller uses logger.exception)."""
    extras = " ".join(f"{k}={v}" for k, v in sorted(safe_ctx.items()) if v is not None)
    if extras:
        logger.exception("PAIRING_FAILED stage=%s %s", stage, extras)
    else:
        logger.exception("PAIRING_FAILED stage=%s", stage)
