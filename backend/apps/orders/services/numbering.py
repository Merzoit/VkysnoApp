from __future__ import annotations

from django.db import connection

ORDER_NUMBER_SEQUENCE = "orders_order_number_seq"


def next_order_number() -> int:
    """Allocate the next order number from a PostgreSQL sequence (gaps allowed)."""
    with connection.cursor() as cursor:
        cursor.execute(f"SELECT nextval('{ORDER_NUMBER_SEQUENCE}')")
        row = cursor.fetchone()
    return int(row[0])
