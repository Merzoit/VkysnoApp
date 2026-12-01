from __future__ import annotations

from hashlib import sha256

from django.core.cache import cache

# Cache-backed brute-force protection for panel login (no plaintext passwords stored).
MAX_FAILURES = 5
WINDOW_SECONDS = 15 * 60


def _key(username: str, ip: str) -> str:
    identity = f"{ip}:{username.strip().casefold()}".encode()
    return f"panel_login_fail:{sha256(identity).hexdigest()}"


def is_blocked(username: str, ip: str) -> bool:
    return int(cache.get(_key(username, ip), 0) or 0) >= MAX_FAILURES


def register_failure(username: str, ip: str) -> int:
    key = _key(username, ip)
    if cache.add(key, 1, WINDOW_SECONDS):
        return 1
    try:
        return cache.incr(key)
    except ValueError:
        # The previous window expired between add and incr.
        cache.add(key, 1, WINDOW_SECONDS)
        return 1


def clear_failures(username: str, ip: str) -> None:
    cache.delete(_key(username, ip))
