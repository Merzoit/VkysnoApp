from django.db import migrations


STATIONS = (
    ("HOT", "Горячий цех", 1),
    ("COLD", "Холодный цех", 2),
    ("GRILL", "Гриль", 3),
)


def seed_stations(apps, schema_editor):
    KitchenStation = apps.get_model("kitchen", "KitchenStation")
    for code, name, sort_order in STATIONS:
        KitchenStation.objects.get_or_create(
            code=code,
            defaults={"name": name, "sort_order": sort_order, "is_active": True, "version": 1},
        )


def unseed_stations(apps, schema_editor):
    KitchenStation = apps.get_model("kitchen", "KitchenStation")
    KitchenStation.objects.filter(code__in=[code for code, *_ in STATIONS]).delete()


class Migration(migrations.Migration):
    dependencies = [
        ("kitchen", "0001_initial"),
    ]

    operations = [
        migrations.RunPython(seed_stations, unseed_stations),
    ]
