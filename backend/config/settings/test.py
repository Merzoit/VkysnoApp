"""Pytest settings — PostgreSQL + Redis from env, Channels via Redis."""

import base64
import secrets

from .base import *  # noqa: F403

DEBUG = False
CUSTOMER_QR_ENCRYPTION_KEY = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode()
PASSWORD_HASHERS = [
    "django.contrib.auth.hashers.MD5PasswordHasher",
]
CACHES = {
    **CACHES,  # noqa: F405
    "customer_throttling": {
        "BACKEND": "django.core.cache.backends.locmem.LocMemCache",
        "LOCATION": "customer-throttle-tests",
    },
}

# Prefer dedicated test DB name when provided
DATABASES["default"]["NAME"] = env("POSTGRES_TEST_DB", env("POSTGRES_DB", "vkysno"))  # noqa: F405

# Tight pairing limits so throttle tests finish quickly.
REST_FRAMEWORK = {
    **REST_FRAMEWORK,  # noqa: F405
    "DEFAULT_THROTTLE_RATES": {
        "device_pair": "100/hour",
        "device_pair_burst": "3/min",
    },
}
