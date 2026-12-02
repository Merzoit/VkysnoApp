import hashlib
import secrets

from django.db import connection, transaction
from django.utils import timezone

from apps.core.models import AuditLog

from .errors import CustomerError
from .models import (
    ConsentKind, Customer, CustomerConsent, CustomerMatchRequest, CustomerOperation,
    CustomerQRToken, CustomerSource, CustomerStatus, QRStatus, RequestStatus,
)
from .qr_storage import encrypt_qr
from .validation import normalize_phone, validate_birth_date, validate_qr


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def lock_key(namespace, value):
    # Serializes operations even before the row they concern exists.
    key = int.from_bytes(bytes.fromhex(digest(f"customers:{namespace}:{value}"))[:8], signed=True)
    with connection.cursor() as cursor:
        cursor.execute("SELECT pg_advisory_xact_lock(%s)", [key])


def audit(customer, action, *, actor=None, device=None, payload=None):
    AuditLog.objects.create(
        action=f"CUSTOMER_{action}", entity_type="customer", entity_id=str(customer.pk),
        actor_user=actor, device=device, payload=payload or {},
    )


def get_locked_customer(customer_id):
    customer = Customer.objects.select_for_update(no_key=True).filter(pk=customer_id).first()
    if customer is None:
        raise CustomerError("NOT_FOUND", "Customer not found.", 404)
    if (
        customer.status == CustomerStatus.BLOCKED and customer.block_until is not None
        and customer.block_until <= timezone.now()
    ):
        unblock_customer(customer, automatic=True)
    return customer


def require_active(customer):
    if customer.status != CustomerStatus.ACTIVE:
        raise CustomerError("CUSTOMER_UNAVAILABLE", "Customer account is unavailable.", 403)


def unblock_customer(customer, *, actor=None, automatic=False):
    if customer.status == CustomerStatus.BLOCKED:
        customer.status = CustomerStatus.ACTIVE
        customer.blocked_at = customer.blocked_by = customer.block_until = None
        customer.block_reason = ""
        customer.save(update_fields=["status", "blocked_at", "blocked_by", "block_until", "block_reason", "updated_at"])
        audit(customer, "UNBLOCKED", actor=actor, payload={"automatic": automatic})


def _record_consent(customer, kind, accepted, source, *, version="", at=None, actor=None, device=None):
    CustomerConsent.objects.create(
        customer=customer, kind=kind, accepted=accepted, source=source, version=version,
        operator=actor, accepted_at=at or timezone.now(),
    )
    audit(customer, "CONSENT_RECORDED", actor=actor, device=device, payload={"kind": kind, "accepted": accepted})


def set_marketing(customer, accepted, source, *, at=None, actor=None, device=None):
    at = at or timezone.now()
    previous = customer.marketing_consent_updated_at
    if previous is not None and (at <= previous or customer.marketing_consent == accepted):
        return
    customer.marketing_consent = accepted
    customer.marketing_consent_updated_at = at
    customer.save(update_fields=["marketing_consent", "marketing_consent_updated_at", "updated_at"])
    _record_consent(customer, ConsentKind.MARKETING, accepted, source, at=at, actor=actor, device=device)


def _reserve_qr(raw_token):
    validate_qr(raw_token)
    token_hash = digest(raw_token)
    lock_key("qr", token_hash)
    if (
        CustomerQRToken.objects.filter(token_hash=token_hash).exists()
        or CustomerMatchRequest.objects.filter(reserved_qr_hash=token_hash).exists()
    ):
        raise CustomerError("QR_TOKEN_CONFLICT", "QR token was already used.")
    return token_hash


@transaction.atomic
def register_customer(data, *, actor=None, device=None, verified_phone=False):
    phone = normalize_phone(data["phone"])
    validate_birth_date(data["birth_date"])
    local_id = data.get("local_id")
    supplied_qr = data.get("qr_token")
    consent_at = data.get("consent_accepted_at") or timezone.now()
    if local_id is not None:
        if device is None or not supplied_qr:
            raise CustomerError("OFFLINE_IDENTITY_REQUIRED", "Offline registration requires a device and QR token.", 400)
        lock_key("local", local_id)
        if Customer.objects.filter(local_id=local_id).exists() or CustomerMatchRequest.objects.filter(local_id=local_id).exists():
            raise CustomerError("LOCAL_ID_CONFLICT", "This local customer identity is already registered.")
    lock_key("phone", phone)
    owner = Customer.objects.select_for_update(no_key=True).filter(phone=phone, phone_verified=True).first()
    if owner is not None and local_id is None:
        raise CustomerError("CUSTOMER_SIGN_IN_REQUIRED", "Confirm the phone to access the existing account.")
    raw_qr = supplied_qr or secrets.token_urlsafe(32)
    token_hash = _reserve_qr(raw_qr)
    if owner is not None:
        match = CustomerMatchRequest.objects.create(
            local_id=local_id, customer=owner, device=device, reserved_qr_hash=token_hash,
            consent_source=data["consent_source"], consent_version=data["consent_version"],
            consent_accepted_at=consent_at, consent_operator=actor, marketing_consent=data.get("marketing_consent"),
        )
        audit(owner, "MATCH_REQUESTED", actor=actor, device=device, payload={"match_id": str(match.pk)})
        return None, match, None

    customer = Customer.objects.create(
        first_name=data["first_name"], last_name=data.get("last_name", ""), phone=phone,
        phone_verified=verified_phone, birth_date=data["birth_date"], email=data.get("email", ""),
        registration_source=data["registration_source"], local_id=local_id, registration_device=device,
    )
    audit(customer, "CREATED", actor=actor, device=device)
    if verified_phone:
        audit(customer, "PHONE_CONFIRMED")
    _record_consent(customer, ConsentKind.PERSONAL_DATA, True, data["consent_source"],
                    version=data["consent_version"], at=consent_at, actor=actor, device=device)
    if "marketing_consent" in data:
        set_marketing(customer, data["marketing_consent"], data["consent_source"],
                      at=consent_at, actor=actor, device=device)
    CustomerQRToken.objects.create(
        customer=customer, token_hash=token_hash, created_by=actor,
        encrypted_token=encrypt_qr(raw_qr, customer.pk, token_hash),
    )
    audit(customer, "QR_REGISTERED", actor=actor, device=device)
    return customer, None, raw_qr


@transaction.atomic
def confirm_verified_phone(customer_id, verified_phone, *, change_number=False):
    """Trusted caller must first verify possession with its SMS provider."""
    phone = normalize_phone(verified_phone)
    lock_key("phone", phone)
    customer = get_locked_customer(customer_id)
    require_active(customer)
    if customer.phone != phone and not change_number:
        raise CustomerError("PHONE_CONFIRMATION_MISMATCH", "Phone confirmation does not match the account.", 403)
    if Customer.objects.filter(phone=phone, phone_verified=True).exclude(pk=customer_id).exists():
        raise CustomerError("CUSTOMER_SIGN_IN_REQUIRED", "The confirmed phone belongs to an existing account.")
    if customer.phone != phone or not customer.phone_verified:
        if customer.phone != phone:
            revoke_sessions(customer)
            audit(customer, "UPDATED", payload={"fields": ["phone"]})
        customer.phone = phone
        customer.phone_verified = True
        customer.save(update_fields=["phone", "phone_verified", "updated_at"])
        audit(customer, "PHONE_CONFIRMED")
    return customer


def revoke_sessions(customer):
    customer.sessions.filter(revoked_at__isnull=True).update(revoked_at=timezone.now())


def revoke_qr(customer, reason, *, actor=None):
    updated = customer.qr_tokens.filter(status=QRStatus.ACTIVE).update(
        status=QRStatus.REVOKED, revoked_at=timezone.now(), revoked_reason=reason, encrypted_token=None,
    )
    if updated:
        audit(customer, "QR_REVOKED", actor=actor, payload={"reason": reason})


def rotate_qr(customer, *, actor=None):
    require_active(customer)
    raw_qr = secrets.token_urlsafe(32)
    token_hash = _reserve_qr(raw_qr)
    encrypted = encrypt_qr(raw_qr, customer.pk, token_hash)
    revoke_qr(customer, "ROTATED", actor=actor)
    CustomerQRToken.objects.create(
        customer=customer, token_hash=token_hash, created_by=actor, encrypted_token=encrypted,
    )
    audit(customer, "QR_ROTATED", actor=actor)
    return raw_qr


def _update_profile_fields(customer, data, *, actor=None, device=None):
    changed = []
    for field in ("first_name", "last_name", "birth_date", "email"):
        if field in data and getattr(customer, field) != data[field]:
            setattr(customer, field, data[field])
            changed.append(field)
    if changed:
        fields = [*changed, "updated_at"]
        if "email" in changed:
            customer.email_verified = False
            fields.append("email_verified")
        customer.save(update_fields=fields)
        audit(customer, "UPDATED", actor=actor, device=device, payload={"fields": changed})


def change_profile(customer, data, *, actor=None, device=None):
    require_active(customer)
    _update_profile_fields(customer, data, actor=actor, device=device)
    if "marketing_consent" in data:
        set_marketing(customer, data["marketing_consent"], CustomerSource.POS, actor=actor, device=device)


@transaction.atomic
def edit_customer_by_admin(customer_id, data, *, actor):
    phone = normalize_phone(data["phone"])
    validate_birth_date(data["birth_date"])
    # Take the phone lock before the customer lock, as in phone confirmation.
    lock_key("phone", phone)
    customer = get_locked_customer(customer_id)
    if customer.status not in (CustomerStatus.ACTIVE, CustomerStatus.BLOCKED):
        require_active(customer)
    if customer.phone != phone:
        if Customer.objects.filter(phone=phone, phone_verified=True).exclude(pk=customer_id).exists():
            raise CustomerError("CUSTOMER_SIGN_IN_REQUIRED", "The confirmed phone belongs to an existing account.")
        customer.phone = phone
        customer.phone_verified = False
        customer.save(update_fields=["phone", "phone_verified", "updated_at"])
        revoke_sessions(customer)
        audit(customer, "PHONE_CHANGED", actor=actor)
    _update_profile_fields(customer, data, actor=actor)
    return customer


def local_identity(local_id, device):
    lock_key("local", local_id)
    match = CustomerMatchRequest.objects.select_for_update().filter(local_id=local_id, device=device).first()
    if match is not None:
        return match.customer_id, match
    return Customer.objects.filter(local_id=local_id, registration_device=device).values_list("pk", flat=True).first(), None


def audit_order_link(order, *, actor=None, device=None):
    AuditLog.objects.create(
        action="CUSTOMER_ORDER_LINKED", entity_type="order", entity_id=str(order.pk),
        actor_user=actor, device=device, payload={"customer_id": str(order.customer_id)},
    )


@transaction.atomic
def resolve_verified_match(match_id, verified_phone):
    """Attach the verified alias and pending orders after successful SMS verification."""
    from apps.orders.models import Order

    match = CustomerMatchRequest.objects.select_for_update().filter(pk=match_id).first()
    if match is None:
        raise CustomerError("NOT_FOUND", "Match request not found.", 404)
    customer = get_locked_customer(match.customer_id)
    require_active(customer)
    if not customer.phone_verified or normalize_phone(verified_phone) != customer.phone:
        raise CustomerError("PHONE_CONFIRMATION_MISMATCH", "Phone confirmation does not match.", 403)
    if match.status == RequestStatus.RESOLVED:
        return customer
    if match.status != RequestStatus.PENDING:
        raise CustomerError("MATCH_UNAVAILABLE", "Match request cannot be resolved.")
    match.status = RequestStatus.RESOLVED
    match.resolved_at = timezone.now()
    match.save(update_fields=["status", "resolved_at"])
    for order in Order.objects.select_for_update().filter(customer_match=match, customer__isnull=True).iterator():
        order.customer = customer
        order.save(update_fields=["customer"])
        audit_order_link(order, device=match.device)
    _record_consent(
        customer, ConsentKind.PERSONAL_DATA, True, match.consent_source, version=match.consent_version,
        at=match.consent_accepted_at, actor=match.consent_operator, device=match.device,
    )
    if match.marketing_consent is not None:
        # A POS conflict does not change the existing account's marketing preference.
        _record_consent(customer, ConsentKind.MARKETING, match.marketing_consent, match.consent_source,
                        at=match.consent_accepted_at, actor=match.consent_operator, device=match.device)
    audit(customer, "MATCH_RESOLVED", device=match.device, payload={"match_id": str(match.pk)})
    return customer


@transaction.atomic
def sync_customer(operation_id, operation_type, data, *, actor, device):
    from apps.orders.services.idempotency import hash_normalized

    request_data = data.copy()
    if request_data.get("qr_token"):
        request_data["qr_token"] = digest(request_data["qr_token"])
    request_hash = hash_normalized({"type": operation_type, "payload": request_data})
    lock_key("operation", operation_id)
    previous = CustomerOperation.objects.filter(pk=operation_id).first()
    if previous:
        if previous.device_id != device.pk or previous.request_hash != request_hash:
            raise CustomerError("IDEMPOTENCY_CONFLICT", "Operation ID was already used for a different request.")
        if previous.match_id:
            match = CustomerMatchRequest.objects.select_for_update().get(pk=previous.match_id)
            customer = get_locked_customer(match.customer_id) if match.status == RequestStatus.RESOLVED else None
            if operation_type == "UPDATE" and previous.customer_id is None and customer is not None:
                change_profile(customer, data, actor=actor, device=device)
                previous.customer = customer
                previous.save(update_fields=["customer"])
            return customer, match
        customer = get_locked_customer(previous.customer_id)
        if operation_type == "REGISTER" and data.get("qr_token") and customer.status == CustomerStatus.ACTIVE:
            token = customer.qr_tokens.filter(
                token_hash=request_data["qr_token"], status=QRStatus.ACTIVE, encrypted_token__isnull=True,
            ).first()
            if token is not None:
                token.encrypted_token = encrypt_qr(data["qr_token"], customer.pk, token.token_hash)
                token.save(update_fields=["encrypted_token"])
                audit(customer, "QR_STORAGE_RESTORED", actor=actor, device=device)
        return customer, None
    if operation_type in ("REGISTER", "POS_REGISTER"):
        customer, match, _ = register_customer(data, actor=actor, device=device)
    else:
        customer_id, match = (data.get("customer_id"), None)
        if data.get("local_id"):
            customer_id, match = local_identity(data["local_id"], device)
        if match is not None and match.status != RequestStatus.RESOLVED:
            customer = None
        else:
            customer = get_locked_customer(customer_id)
            change_profile(customer, data, actor=actor, device=device)
    CustomerOperation.objects.create(
        pk=operation_id, request_hash=request_hash, device=device, customer=customer, match=match,
        issued_qr=(
            customer.qr_tokens.get(status=QRStatus.ACTIVE)
            if operation_type == "POS_REGISTER" and customer is not None else None
        ),
    )
    return customer, match
