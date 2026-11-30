from __future__ import annotations

from typing import Final

TYPE_CONNECTION_READY: Final = "connection.ready"
TYPE_PING: Final = "ping"
TYPE_PONG: Final = "pong"
TYPE_ERROR: Final = "error"
TYPE_ITEMS_CREATED: Final = "kitchen.items.created"
TYPE_ITEM_STATUS_CHANGED: Final = "kitchen.item.status_changed"

MAX_INCOMING_BYTES: Final = 4096
PING_MIN_INTERVAL_SECONDS: Final = 1.0


def station_group_name(station_id) -> str:
    return f"kitchen_station_{station_id}"
