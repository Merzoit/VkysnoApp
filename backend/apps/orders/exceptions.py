from __future__ import annotations


class OrderDomainError(Exception):
    """Domain error raised by order services; mapped to API error payload by views."""

    code = "ORDER_ERROR"
    status_code = 400
    message = "Order operation failed"

    def __init__(self, message: str | None = None, *, details: dict | None = None):
        self.message = message or self.message
        self.details = details or {}
        super().__init__(self.message)


class PriceConflictError(OrderDomainError):
    code = "PRICE_CONFLICT"
    status_code = 409
    message = "Client product snapshot does not match current catalog"


class MenuVersionStaleError(OrderDomainError):
    code = "MENU_VERSION_STALE"
    status_code = 409
    message = "Submitted menu version is outdated"


class IdempotencyConflictError(OrderDomainError):
    code = "IDEMPOTENCY_CONFLICT"
    status_code = 409
    message = "Idempotency key reused with a different payload"


class BonusRedeemRequiredError(OrderDomainError):
    code = "BONUS_REDEEM_REQUIRED"
    status_code = 400
    message = "bonus_to_spend requires a confirmed server redeem (not available in this stage)"


class ValidationDomainError(OrderDomainError):
    code = "VALIDATION_ERROR"
    status_code = 400
    message = "Invalid order request"


class OrderNotFoundError(OrderDomainError):
    code = "NOT_FOUND"
    status_code = 404
    message = "Order not found"


class OrderStateError(OrderDomainError):
    code = "ORDER_STATE_ERROR"
    status_code = 409
    message = "Order state does not allow this operation"
