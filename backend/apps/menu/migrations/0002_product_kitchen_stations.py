# Multi-station menu: Product.kitchen_stations M2M + data backfill from kitchen_station.

from django.db import migrations, models


def forwards_copy_primary_to_m2m(apps, schema_editor):
    Product = apps.get_model("menu", "Product")
    Through = apps.get_model("menu", "Product").kitchen_stations.through
    for product in Product.objects.all().iterator():
        if product.kitchen_station_id is None:
            continue
        Through.objects.get_or_create(
            product_id=product.id,
            kitchenstation_id=product.kitchen_station_id,
        )


def backwards_noop(apps, schema_editor):
    # Keep M2M rows; dropping the field removes the through table.
    pass


class Migration(migrations.Migration):
    dependencies = [
        ("kitchen", "0002_seed_stations"),
        ("menu", "0001_initial_menu"),
    ]

    operations = [
        migrations.AddField(
            model_name="product",
            name="kitchen_stations",
            field=models.ManyToManyField(
                blank=True,
                help_text="All stations that must prepare this dish (independent KitchenTasks).",
                related_name="menu_products",
                to="kitchen.kitchenstation",
            ),
        ),
        migrations.AlterField(
            model_name="product",
            name="kitchen_station",
            field=models.ForeignKey(
                help_text=(
                    "Legacy primary station (compat). Prefer kitchen_stations M2M. "
                    "Kept in sync as the first station by sort_order/code."
                ),
                on_delete=models.deletion.PROTECT,
                related_name="products",
                to="kitchen.kitchenstation",
            ),
        ),
        migrations.RunPython(forwards_copy_primary_to_m2m, backwards_noop),
    ]
