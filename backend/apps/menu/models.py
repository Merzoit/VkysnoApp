from __future__ import annotations

import uuid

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
