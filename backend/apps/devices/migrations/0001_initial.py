import uuid

import django.db.models.deletion
from django.conf import settings
from django.db import migrations, models


class Migration(migrations.Migration):
    initial = True

    dependencies = [
        ("accounts", "0002_seed_roles"),
        ("kitchen", "0002_seed_stations"),
        migrations.swappable_dependency(settings.AUTH_USER_MODEL),
    ]

    operations = [
        migrations.CreateModel(
            name="Device",
            fields=[
                ("id", models.UUIDField(default=uuid.uuid4, editable=False, primary_key=True, serialize=False)),
                (
                    "name",
                    models.CharField(max_length=128),
                ),
                (
                    "device_type",
                    models.CharField(
                        choices=[("OPERATOR", "Operator tablet"), ("KITCHEN", "Kitchen tablet")],
                        max_length=32,
                    ),
                ),
                ("auth_token_hash", models.CharField(max_length=64)),
                ("token_revoked_at", models.DateTimeField(blank=True, null=True)),
                ("is_active", models.BooleanField(default=True)),
                ("last_seen_at", models.DateTimeField(blank=True, null=True)),
                ("registered_at", models.DateTimeField(auto_now_add=True)),
                ("app_version", models.CharField(blank=True, max_length=64)),
                ("meta", models.JSONField(blank=True, default=dict)),
                (
                    "kitchen_station",
                    models.ForeignKey(
                        blank=True,
                        null=True,
                        on_delete=django.db.models.deletion.PROTECT,
                        related_name="devices",
                        to="kitchen.kitchenstation",
                    ),
                ),
                (
                    "role",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.PROTECT,
                        related_name="devices",
                        to="accounts.role",
                    ),
                ),
            ],
            options={"ordering": ["registered_at"]},
        ),
        migrations.CreateModel(
            name="DevicePairingCode",
            fields=[
                ("id", models.UUIDField(default=uuid.uuid4, editable=False, primary_key=True, serialize=False)),
                ("code_hash", models.CharField(max_length=64, unique=True)),
                (
                    "device_type",
                    models.CharField(
                        choices=[("OPERATOR", "Operator tablet"), ("KITCHEN", "Kitchen tablet")],
                        max_length=32,
                    ),
                ),
                ("expires_at", models.DateTimeField()),
                ("used_at", models.DateTimeField(blank=True, null=True)),
                ("created_at", models.DateTimeField(auto_now_add=True)),
                ("is_revoked", models.BooleanField(default=False)),
                ("name_hint", models.CharField(blank=True, max_length=128)),
                (
                    "created_by",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.PROTECT,
                        related_name="created_pairing_codes",
                        to=settings.AUTH_USER_MODEL,
                    ),
                ),
                (
                    "kitchen_station",
                    models.ForeignKey(
                        blank=True,
                        null=True,
                        on_delete=django.db.models.deletion.PROTECT,
                        related_name="pairing_codes",
                        to="kitchen.kitchenstation",
                    ),
                ),
                (
                    "role",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.PROTECT,
                        related_name="pairing_codes",
                        to="accounts.role",
                    ),
                ),
                (
                    "used_by_device",
                    models.ForeignKey(
                        blank=True,
                        null=True,
                        on_delete=django.db.models.deletion.SET_NULL,
                        related_name="pairing_code_used",
                        to="devices.device",
                    ),
                ),
            ],
            options={"ordering": ["-created_at"]},
        ),
    ]
