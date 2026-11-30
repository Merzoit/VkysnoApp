"""Aggregate KitchenTask statuses → OrderItem.status and Order.cooking_status."""

from __future__ import annotations

from apps.orders.models import CookingStatus, OrderItemStatus


def aggregate_item_status(task_statuses: list[str]) -> str:
    """
    Derive OrderItem.status from its KitchenTask statuses.

    - empty → NEW (never READY)
    - all NEW → NEW
    - all READY → READY (every assigned station confirmed)
    - all CANCELLED → CANCELLED
    - any PREPARING → PREPARING
    - mixed READY/NEW/CANCELLED without universal READY → PREPARING
    """
    if not task_statuses:
        return OrderItemStatus.NEW

    statuses = set(task_statuses)
    if statuses == {OrderItemStatus.NEW}:
        return OrderItemStatus.NEW
    if statuses == {OrderItemStatus.READY}:
        return OrderItemStatus.READY
    if statuses == {OrderItemStatus.CANCELLED}:
        return OrderItemStatus.CANCELLED
    if OrderItemStatus.PREPARING in statuses:
        return OrderItemStatus.PREPARING
    # READY+NEW, READY+CANCELLED, NEW+CANCELLED, etc. — not fully ready.
    return OrderItemStatus.PREPARING


def recompute_cooking_status(item_statuses: list[str]) -> str:
    """
    Aggregate order cooking status from item statuses.

    - all NEW → NEW
    - any PREPARING → IN_PROGRESS
    - all terminal and at least one READY → READY
    - all CANCELLED → CANCELLED
    - mix of NEW and terminal without PREPARING → IN_PROGRESS (work started/partial)
    """
    if not item_statuses:
        return CookingStatus.NEW

    statuses = set(item_statuses)
    if statuses == {OrderItemStatus.NEW}:
        return CookingStatus.NEW
    if statuses == {OrderItemStatus.CANCELLED}:
        return CookingStatus.CANCELLED
    if OrderItemStatus.PREPARING in statuses:
        return CookingStatus.IN_PROGRESS

    terminal = {OrderItemStatus.READY, OrderItemStatus.CANCELLED}
    if statuses <= terminal and OrderItemStatus.READY in statuses:
        return CookingStatus.READY

    if OrderItemStatus.NEW in statuses and statuses - {OrderItemStatus.NEW}:
        return CookingStatus.IN_PROGRESS

    return CookingStatus.IN_PROGRESS
