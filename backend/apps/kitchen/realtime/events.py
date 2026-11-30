from __future__ import annotations

from typing import Final

TYPE_CONNECTION_READY: Final = "connection.ready"
TYPE_PING: Final = "ping"
TYPE_PONG: Final = "pong"
TYPE_ERROR: Final = "error"
TYPE_ITEMS_CREATED: Final = "kitchen.items.created"
TYPE_ITEM_STATUS_CHANGED: Final = "kitchen.item.status_changed"

MAX_INCOMING_BYTES: Final = 4096
# Per-connection incoming message rate limit (all message types).
INCOMING_RATE_LIMIT_COUNT: Final = 10
INCOMING_RATE_WINDOW_SECONDS: Final = 1.0
# After this many consecutive rate-limit hits, close the socket to avoid error floods.
INCOMING_RATE_LIMIT_CLOSE_AFTER: Final = 5


def station_group_name(station_id) -> str:
    return f"kitchen_station_{station_id}"
