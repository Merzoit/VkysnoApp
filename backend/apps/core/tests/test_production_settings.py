import pytest

from config.settings.production import validate_production_config


def test_production_settings_reject_weak_secret():
    with pytest.raises(RuntimeError, match="DJANGO_SECRET_KEY"):
        validate_production_config(
            secret_key="unsafe-dev-secret-change-me",
            allowed_hosts=["pos.local"],
            debug=False,
        )


def test_production_settings_reject_empty_hosts():
    with pytest.raises(RuntimeError, match="DJANGO_ALLOWED_HOSTS"):
        validate_production_config(
            secret_key="production-grade-secret-key-with-enough-entropy-0123456789",
            allowed_hosts=[],
            debug=False,
        )


def test_production_settings_ok_with_strong_secret():
    validate_production_config(
        secret_key="production-grade-secret-key-with-enough-entropy-0123456789",
        allowed_hosts=["192.168.1.10", "pos.local"],
        debug=False,
    )
