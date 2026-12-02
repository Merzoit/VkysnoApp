from django.db import transaction
from django.utils import timezone

from .errors import CustomerError
from .identity import audit, get_locked_customer, require_active, revoke_qr, revoke_sessions, unblock_customer
from .models import CustomerDeletionRequest, CustomerStatus, RequestStatus


@transaction.atomic
def set_block(customer_id, *, actor, reason, until):
    customer = get_locked_customer(customer_id)
    if customer.status not in (CustomerStatus.ACTIVE, CustomerStatus.BLOCKED):
        require_active(customer)
    if until is not None and until <= timezone.now():
        raise CustomerError("INVALID_BLOCK_UNTIL", "Block end must be in the future.", 400)
    customer.status = CustomerStatus.BLOCKED
    customer.blocked_at = timezone.now()
    customer.blocked_by = actor
    customer.block_reason = reason
    customer.block_until = until
    customer.save(update_fields=["status", "blocked_at", "blocked_by", "block_reason", "block_until", "updated_at"])
    revoke_sessions(customer)
    audit(customer, "BLOCKED", actor=actor, payload={"temporary": until is not None})
    return customer


@transaction.atomic
def clear_block(customer_id, *, actor):
    customer = get_locked_customer(customer_id)
    if customer.status not in (CustomerStatus.ACTIVE, CustomerStatus.BLOCKED):
        require_active(customer)
    unblock_customer(customer, actor=actor)
    return customer


def request_deletion(customer):
    if customer.status == CustomerStatus.PENDING_DELETION:
        return customer.deletion_requests.get(status=RequestStatus.PENDING)
    require_active(customer)
    deletion = CustomerDeletionRequest.objects.create(customer=customer)
    customer.status = CustomerStatus.PENDING_DELETION
    customer.save(update_fields=["status", "updated_at"])
    audit(customer, "DELETION_REQUESTED", payload={"request_id": str(deletion.pk)})
    return deletion


def cancel_deletion(customer, deletion_id):
    return _finish_deletion(customer, deletion_id, RequestStatus.CANCELLED)


@transaction.atomic
def review_deletion(customer_id, deletion_id, *, actor, approve, reason=""):
    customer = get_locked_customer(customer_id)
    if not approve and not reason:
        raise CustomerError("DELETION_REASON_REQUIRED", "Rejection reason is required.", 400)
    return _finish_deletion(
        customer, deletion_id, RequestStatus.RESOLVED if approve else RequestStatus.REJECTED,
        actor=actor, reason=reason,
    )


def _finish_deletion(customer, deletion_id, status, *, actor=None, reason=""):
    deletion = customer.deletion_requests.filter(pk=deletion_id).first()
    if deletion is None:
        raise CustomerError("NOT_FOUND", "Deletion request not found.", 404)
    if deletion.status == status:
        return deletion
    if deletion.status != RequestStatus.PENDING or customer.status != CustomerStatus.PENDING_DELETION:
        raise CustomerError("DELETION_ALREADY_DECIDED", "Deletion request is no longer pending.")
    deletion.status = status
    deletion.resolved_at = timezone.now()
    deletion.resolved_by = actor
    deletion.rejection_reason = reason if status == RequestStatus.REJECTED else ""
    deletion.save(update_fields=["status", "resolved_at", "resolved_by", "rejection_reason"])
    if status == RequestStatus.RESOLVED:
        revoke_sessions(customer)
        revoke_qr(customer, "DELETED", actor=actor)
        customer.status = CustomerStatus.DELETED
        customer.first_name = customer.last_name = customer.phone = customer.email = ""
        customer.birth_date = None
        customer.phone_verified = customer.email_verified = customer.marketing_consent = False
        customer.marketing_consent_updated_at = None
        customer.save(update_fields=[
            "status", "first_name", "last_name", "phone", "email", "birth_date",
            "phone_verified", "email_verified", "marketing_consent", "marketing_consent_updated_at", "updated_at",
        ])
    else:
        customer.status = CustomerStatus.ACTIVE
        customer.save(update_fields=["status", "updated_at"])
    event = {
        RequestStatus.RESOLVED: "DELETION_APPROVED", RequestStatus.REJECTED: "DELETION_REJECTED",
        RequestStatus.CANCELLED: "DELETION_CANCELLED",
    }[status]
    audit(customer, event, actor=actor, payload={"request_id": str(deletion.pk)})
    return deletion
