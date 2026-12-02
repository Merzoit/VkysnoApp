from __future__ import annotations

import hashlib
import json
from datetime import date, datetime
from typing import Any
from uuid import UUID


def _canon(value: Any) -> Any:
    if isinstance(value, UUID):
        return str(value)
    if isinstance(value, datetime):
        return value.isoformat()
    if isinstance(value, date):
        return value.isoformat()
    if isinstance(value, dict):
        return {str(k): _canon(v) for k, v in sorted(value.items(), key=lambda kv: str(kv[0]))}
    if isinstance(value, (list, tuple)):
        return [_canon(v) for v in value]
    return value


def hash_normalized(payload: dict) -> str:
    raw = json.dumps(_canon(payload), ensure_ascii=False, separators=(",", ":"), sort_keys=True)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def hash_create_request(payload: dict) -> str:
    """
    Hash a normalized create payload for strict idempotency.

    Includes identifiers and business fields that define the create intent.
    """
    items = []
    for item in payload.get("items") or []:
        snap = item.get("client_snapshot") or {}
        items.append(
            {
                "id": str(item["id"]),
                "product_id": str(item["product_id"]),
                "quantity": int(item["quantity"]),
                "comment": item.get("comment") or "",
                "client_snapshot": {
                    "product_name": snap.get("product_name") or "",
                    "unit_price": int(snap.get("unit_price")),
                    "discount": int(snap.get("discount", 0)),
                    "kitchen_station_code": snap.get("kitchen_station_code") or "",
                    "menu_version": int(snap.get("menu_version")),
                },
            }
        )
    items.sort(key=lambda row: row["id"])

    customer_id = payload.get("customer_id")
    normalized = {
        "id": str(payload["id"]),
        "operation_id": str(payload["operation_id"]),
        "customer_id": str(customer_id) if customer_id is not None else None,
        "comment": payload.get("comment") or "",
        "client_created_at": _canon(payload.get("client_created_at")),
        "menu_version": int(payload["menu_version"]),
        "bonus_to_spend": int(payload.get("bonus_to_spend") or 0),
        "promotion_ids": sorted(str(x) for x in (payload.get("promotion_ids") or [])),
        "items": items,
    }
    if payload.get("customer_local_id") is not None:
        normalized["customer_local_id"] = str(payload["customer_local_id"])
    return hash_normalized(normalized)


def hash_payment_request(
    *,
    operation_id,
    payment_method: str,
    payment_reference: str,
    paid_at,
) -> str:
    """Hash normalized confirm-payment payload for strict idempotency."""
    normalized = {
        "operation_id": str(operation_id),
        "payment_method": payment_method or "",
        "payment_reference": payment_reference or "",
        "paid_at": _canon(paid_at),
    }
    return hash_normalized(normalized)
