"""Pytest settings — PostgreSQL + Redis from env, Channels via Redis."""

from .base import *  # noqa: F403

DEBUG = False
PASSWORD_HASHERS = [
    "django.contrib.auth.hashers.MD5PasswordHasher",
]

# Prefer dedicated test DB name when provided
DATABASES["default"]["NAME"] = env("POSTGRES_TEST_DB", env("POSTGRES_DB", "vkysno"))  # noqa: F405
