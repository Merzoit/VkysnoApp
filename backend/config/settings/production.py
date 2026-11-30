"""Mini PC / production settings."""

import os

from .base import *  # noqa: F403


def validate_production_config(*, secret_key: str, allowed_hosts: list[str], debug: bool) -> None:
    if debug:
        raise RuntimeError("DEBUG must be False in production")
    if not secret_key or secret_key.startswith("unsafe") or "change" in secret_key.lower():
        raise RuntimeError("DJANGO_SECRET_KEY must be set to a strong value in production")
    if not allowed_hosts:
        raise RuntimeError("DJANGO_ALLOWED_HOSTS must be configured in production")


DEBUG = False

# Only enforce when this module is the active settings module.
if os.environ.get("DJANGO_SETTINGS_MODULE") == "config.settings.production":
    validate_production_config(
        secret_key=SECRET_KEY,  # noqa: F405
        allowed_hosts=ALLOWED_HOSTS,  # noqa: F405
        debug=DEBUG,
    )

SECURE_PROXY_SSL_HEADER = ("HTTP_X_FORWARDED_PROTO", "https")
SESSION_COOKIE_SECURE = env_bool("SESSION_COOKIE_SECURE", False)  # noqa: F405
CSRF_COOKIE_SECURE = env_bool("CSRF_COOKIE_SECURE", False)  # noqa: F405
SECURE_CONTENT_TYPE_NOSNIFF = True
X_FRAME_OPTIONS = "DENY"
