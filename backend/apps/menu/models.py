from __future__ import annotations

import uuid

from django.core.exceptions import ValidationError
from django.core.validators import MinValueValidator
from django.db import models

from apps.kitchen.models import KitchenStation


class MenuCategory(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    name = models.CharField(max_length=128)
    description = models.TextField(blank=True)
    image_url = models.URLField(blank=True, max_length=512)
    sort_order = models.PositiveIntegerField(default=0, db_index=True)
    is_active = models.BooleanField(default=True, db_index=True)
    version = models.PositiveIntegerField(default=1)
    created_at = models.DateTimeField(auto_now_add=True)
    updated_at = models.DateTimeField(auto_now=True)

    class Meta:
        ordering = ["sort_order", "name"]
        verbose_name = "Menu category"
        verbose_name_plural = "Menu categories"
        indexes = [
            models.Index(fields=["is_active", "sort_order"]),
        ]

    def __str__(self) -> str:
        return self.name


class Product(models.Model):
    """
    Menu item / dish.

    price is stored in minor currency units (kopecks for RUB) — never float.
    """

    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    category = models.ForeignKey(
        MenuCategory,
        on_delete=models.PROTECT,
        related_name="products",
    )
    name = models.CharField(max_length=128)
    description = models.TextField(blank=True)
    price = models.PositiveIntegerField(
        validators=[MinValueValidator(0)],
        help_text="Price in minor units (kopecks).",
    )
    image_url = models.URLField(blank=True, max_length=512)
    kitchen_station = models.ForeignKey(
        KitchenStation,
        on_delete=models.PROTECT,
        related_name="products",
        help_text=(
            "Legacy primary station (compat). Prefer kitchen_stations M2M. "
            "Kept in sync as the first station by sort_order/code."
        ),
    )
    kitchen_stations = models.ManyToManyField(
        KitchenStation,
        related_name="menu_products",
        blank=True,
        help_text="All stations that must prepare this dish (independent KitchenTasks).",
    )
    prep_time_minutes = models.PositiveIntegerField(null=True, blank=True)
    sort_order = models.PositiveIntegerField(default=0, db_index=True)
    is_active = models.BooleanField(default=True, db_index=True)
    is_available = models.BooleanField(
        default=True,
        db_index=True,
        help_text="Temporary availability for ordering (stop-list flag).",
    )
    version = models.PositiveIntegerField(default=1)
    created_at = models.DateTimeField(auto_now_add=True)
    updated_at = models.DateTimeField(auto_now=True)

    class Meta:
        ordering = ["sort_order", "name"]
        indexes = [
            models.Index(fields=["category", "is_active", "is_available", "sort_order"]),
            models.Index(fields=["kitchen_station", "is_active"]),
        ]

    def __str__(self) -> str:
        return self.name

    @property
    def price_display(self) -> str:
        rubles, kopecks = divmod(self.price, 100)
        return f"{rubles}.{kopecks:02d}"

    def ordered_kitchen_stations(self) -> list[KitchenStation]:
        """Stable station list for API and order creation (sort_order, code)."""
        stations = list(self.kitchen_stations.all().order_by("sort_order", "code"))
        if stations:
            return stations
        if self.kitchen_station_id is not None:
            return [self.kitchen_station]
        return []

    def station_codes(self) -> list[str]:
        return [s.code for s in self.ordered_kitchen_stations()]

    def clean(self) -> None:
        super().clean()
        # M2M may be unset during early ModelForm construction; enforce when set.
        if self.pk is not None:
            codes = self.station_codes()
            if self.is_active and not codes:
                raise ValidationError(
                    {"kitchen_stations": "Active product requires at least one kitchen station."}
                )
            inactive = [
                s.code
                for s in self.kitchen_stations.all()
                if not s.is_active
            ]
            if inactive:
                raise ValidationError(
                    {"kitchen_stations": f"Inactive stations are not allowed: {', '.join(inactive)}"}
                )
