"""Keep legacy Product.kitchen_station and M2M kitchen_stations aligned for compat."""

from __future__ import annotations

from django.db.models.signals import m2m_changed, post_save
from django.dispatch import receiver

from apps.menu.models import Product


@receiver(post_save, sender=Product)
def ensure_m2m_from_primary_station(sender, instance: Product, **kwargs) -> None:
    """
    Product.objects.create(kitchen_station=…) still used by tests/admin.
    If M2M is empty, copy the legacy FK so order creation sees stations.
    """
    if not instance.kitchen_station_id:
        return
    if instance.kitchen_stations.exists():
        return
    instance.kitchen_stations.add(instance.kitchen_station)


@receiver(m2m_changed, sender=Product.kitchen_stations.through)
def sync_primary_station_from_m2m(sender, instance: Product, action: str, **kwargs) -> None:
    if action not in {"post_add", "post_remove", "post_clear"}:
        return
    stations = list(instance.kitchen_stations.all().order_by("sort_order", "code"))
    if not stations:
        return
    primary = stations[0]
    if instance.kitchen_station_id != primary.id:
        Product.objects.filter(pk=instance.pk).update(kitchen_station_id=primary.id)
        instance.kitchen_station_id = primary.id
