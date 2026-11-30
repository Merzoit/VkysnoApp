# KitchenTask model + backfill from OrderItem + receipt.kitchen_task FK.

import uuid

import django.db.models.deletion
from django.db import migrations, models


def forwards_create_tasks_from_items(apps, schema_editor):
    OrderItem = apps.get_model("orders", "OrderItem")
    KitchenTask = apps.get_model("kitchen", "KitchenTask")
    KitchenStation = apps.get_model("kitchen", "KitchenStation")
    Receipt = apps.get_model("kitchen", "KitchenStatusIdempotencyReceipt")

    stations_by_code = {s.code: s for s in KitchenStation.objects.all()}

    for item in OrderItem.objects.all().iterator():
        code = item.kitchen_station_snapshot_code
        station = item.kitchen_station
        if station is None:
            station = stations_by_code.get(code)
        task, created = KitchenTask.objects.get_or_create(
            order_item_id=item.id,
            kitchen_station_snapshot_code=code,
            defaults={
                "id": uuid.uuid4(),
                "kitchen_station": station,
                "status": item.status,
            },
        )
        if not created and task.status != item.status:
            # Do not overwrite if somehow already present with different status.
            pass

    for receipt in Receipt.objects.filter(kitchen_task__isnull=True).iterator():
        task = (
            KitchenTask.objects.filter(order_item_id=receipt.order_item_id)
            .order_by("created_at")
            .first()
        )
        if task is not None:
            Receipt.objects.filter(pk=receipt.pk).update(kitchen_task_id=task.id)


def backwards_delete_tasks(apps, schema_editor):
    KitchenTask = apps.get_model("kitchen", "KitchenTask")
    KitchenTask.objects.all().delete()


class Migration(migrations.Migration):
    dependencies = [
        ("kitchen", "0003_status_idempotency_receipt"),
        ("orders", "0003_kitchen_statuses_and_event_operation"),
        ("menu", "0002_product_kitchen_stations"),
    ]

    operations = [
        migrations.CreateModel(
            name="KitchenTask",
            fields=[
                (
                    "id",
                    models.UUIDField(
                        default=uuid.uuid4, editable=False, primary_key=True, serialize=False
                    ),
                ),
                (
                    "kitchen_station_snapshot_code",
                    models.CharField(db_index=True, max_length=32),
                ),
                ("status", models.CharField(db_index=True, default="NEW", max_length=16)),
                ("created_at", models.DateTimeField(auto_now_add=True, db_index=True)),
                ("updated_at", models.DateTimeField(auto_now=True)),
                (
                    "kitchen_station",
                    models.ForeignKey(
                        blank=True,
                        null=True,
                        on_delete=django.db.models.deletion.PROTECT,
                        related_name="kitchen_tasks",
                        to="kitchen.kitchenstation",
                    ),
                ),
                (
                    "order_item",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.CASCADE,
                        related_name="kitchen_tasks",
                        to="orders.orderitem",
                    ),
                ),
            ],
            options={
                "ordering": ["created_at", "id"],
            },
        ),
        migrations.AddIndex(
            model_name="kitchentask",
            index=models.Index(
                fields=["kitchen_station_snapshot_code", "status"],
                name="kitchen_kit_kitchen_7c1a0e_idx",
            ),
        ),
        migrations.AddIndex(
            model_name="kitchentask",
            index=models.Index(
                fields=["status", "created_at"],
                name="kitchen_kit_status_1f2a3b_idx",
            ),
        ),
        migrations.AddConstraint(
            model_name="kitchentask",
            constraint=models.UniqueConstraint(
                fields=("order_item", "kitchen_station_snapshot_code"),
                name="uniq_kitchen_task_item_station_code",
            ),
        ),
        migrations.AddField(
            model_name="kitchenstatusidempotencyreceipt",
            name="kitchen_task",
            field=models.ForeignKey(
                blank=True,
                null=True,
                on_delete=django.db.models.deletion.CASCADE,
                related_name="status_receipts",
                to="kitchen.kitchentask",
            ),
        ),
        migrations.RunPython(forwards_create_tasks_from_items, backwards_delete_tasks),
    ]
