"""Loopback-only administrative interface, sharing the POS models and database."""

from time import monotonic

from .base import *  # noqa: F403

PANEL_STARTED_MONOTONIC = monotonic()
ROOT_URLCONF = "config.panel_urls"
ASGI_APPLICATION = "config.panel_asgi.application"
DEBUG = False
ALLOWED_HOSTS = ["localhost", "127.0.0.1"]
DATABASES["default"]["OPTIONS"] = {"connect_timeout": 2}  # noqa: F405

SESSION_COOKIE_NAME = "vkysno_panel_session"
SESSION_COOKIE_HTTPONLY = True
SESSION_COOKIE_SAMESITE = "Strict"
SESSION_COOKIE_AGE = 8 * 60 * 60
CSRF_COOKIE_NAME = "vkysno_panel_csrf"
CSRF_COOKIE_SAMESITE = "Strict"
CSRF_TRUSTED_ORIGINS = []
MIDDLEWARE = [middleware for middleware in MIDDLEWARE if middleware not in (  # noqa: F405
    "corsheaders.middleware.CorsMiddleware",
    "whitenoise.middleware.WhiteNoiseMiddleware",
)]
