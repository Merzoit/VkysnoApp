from __future__ import annotations


class KitchenDomainError(Exception):
    code = "KITCHEN_ERROR"
    status_code = 400
    message = "Kitchen operation failed"

    def __init__(self, message: str | None = None, *, details: dict | None = None):
        self.message = message or self.message
        self.details = details or {}
        super().__init__(self.message)


class KitchenItemNotFoundError(KitchenDomainError):
    code = "NOT_FOUND"
    status_code = 404
    message = "Kitchen item not found"


class KitchenStateError(KitchenDomainError):
    code = "ORDER_STATE_ERROR"
    status_code = 409
    message = "Invalid kitchen status transition"


class KitchenIdempotencyConflictError(KitchenDomainError):
    code = "IDEMPOTENCY_CONFLICT"
    status_code = 409
    message = "Idempotency key reused with a different payload"


class KitchenValidationError(KitchenDomainError):
    code = "VALIDATION_ERROR"
    status_code = 400
    message = "Invalid kitchen request"
