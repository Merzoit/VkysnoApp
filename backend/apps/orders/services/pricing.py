from __future__ import annotations

from dataclasses import dataclass

from apps.menu.models import Product


@dataclass(frozen=True)
class PricedLine:
    product: Product
    quantity: int
    unit_price: int
    discount: int
    line_total: int


@dataclass(frozen=True)
class PricingResult:
    lines: list[PricedLine]
    subtotal: int
    discount_total: int
    bonus_spent: int
    total: int
    pricing_snapshot: dict


class PricingService:
    """Server-authoritative base pricing. Client prices are never used for totals."""

    def calculate(self, lines: list[tuple[Product, int]]) -> PricingResult:
        priced: list[PricedLine] = []
        subtotal = 0
        for product, quantity in lines:
            unit_price = int(product.price)
            discount = 0
            line_total = unit_price * quantity
            subtotal += line_total
            priced.append(
                PricedLine(
                    product=product,
                    quantity=quantity,
                    unit_price=unit_price,
                    discount=discount,
                    line_total=line_total,
                )
            )
        discount_total = 0
        bonus_spent = 0
        total = subtotal - discount_total - bonus_spent
        return PricingResult(
            lines=priced,
            subtotal=subtotal,
            discount_total=discount_total,
            bonus_spent=bonus_spent,
            total=total,
            pricing_snapshot={
                "rule": "BASE",
                "currency": "RUB",
                "unit": "kopecks",
                "lines": [
                    {
                        "product_id": str(line.product.id),
                        "quantity": line.quantity,
                        "unit_price": line.unit_price,
                        "discount": line.discount,
                        "line_total": line.line_total,
                    }
                    for line in priced
                ],
            },
        )
