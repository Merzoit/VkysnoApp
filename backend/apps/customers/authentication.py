import re
import secrets
from datetime import timedelta

from django.db import transaction
from django.utils import timezone
from rest_framework.authentication import BaseAuthentication, get_authorization_header
from rest_framework.exceptions import AuthenticationFailed

from .identity import digest, get_locked_customer, require_active
from .models import CustomerSession, CustomerStatus
from .validation import normalize_phone

ACCESS_AGE = timedelta(minutes=15)
REFRESH_AGE = timedelta(days=14)
QR_REAUTH_AGE = timedelta(minutes=5)


def _is_session_token(value):
    return re.fullmatch(r"[A-Za-z0-9_-]{43}", value) is not None


def _mint(session):
    access = secrets.token_urlsafe(32)
    refresh = secrets.token_urlsafe(32)
    now = timezone.now()
    session.access_hash = digest(access)
    session.refresh_hash = digest(refresh)
    session.access_expires_at = min(now + ACCESS_AGE, session.refresh_expires_at)
    session.save()
    return {"access": access, "refresh": refresh, "token_type": "Customer", "expires_at": session.access_expires_at}


@transaction.atomic
def open_verified_session(customer_id, verified_phone):
    """Trusted integration only. The caller must validate a fresh SMS proof first."""
    customer = get_locked_customer(customer_id)
    require_active(customer)
    if not customer.phone_verified or normalize_phone(verified_phone) != customer.phone:
        raise AuthenticationFailed("Phone confirmation required.")
    now = timezone.now()
    return _mint(CustomerSession(
        customer=customer, phone_confirmed_at=now, refresh_expires_at=now + REFRESH_AGE,
    ))


@transaction.atomic
def confirm_session_for_qr(customer_id, session_id, verified_phone):
    """Grant a single rotation after a separate SMS proof verified by a trusted caller."""
    customer = get_locked_customer(customer_id)
    require_active(customer)
    if not customer.phone_verified or normalize_phone(verified_phone) != customer.phone:
        raise AuthenticationFailed("Phone confirmation required.")
    updated = customer.sessions.filter(
        pk=session_id, revoked_at__isnull=True, refresh_expires_at__gt=timezone.now(),
    ).update(qr_confirmed_at=timezone.now())
    if not updated:
        raise AuthenticationFailed("Invalid customer session.")


@transaction.atomic
def refresh_session(raw):
    if not _is_session_token(raw):
        raise AuthenticationFailed("Invalid customer refresh token.")
    token_hash = digest(raw)
    customer_id = CustomerSession.objects.filter(refresh_hash=token_hash).values_list("customer_id", flat=True).first()
    if customer_id is None:
        raise AuthenticationFailed("Invalid customer refresh token.")
    customer = get_locked_customer(customer_id)
    session = CustomerSession.objects.filter(
        refresh_hash=token_hash, revoked_at__isnull=True, refresh_expires_at__gt=timezone.now(),
    ).first()
    if session is None or not _may_authenticate(customer):
        raise AuthenticationFailed("Invalid customer refresh token.")
    return _mint(session)


def _may_authenticate(customer):
    return customer.phone_verified and customer.status in (CustomerStatus.ACTIVE, CustomerStatus.PENDING_DELETION)


def lock_session(request):
    customer = get_locked_customer(request.user.pk)
    session = CustomerSession.objects.filter(
        pk=request.auth.pk, access_hash=request.auth.access_hash, revoked_at__isnull=True,
        access_expires_at__gt=timezone.now(),
    ).first()
    if session is None or not _may_authenticate(customer):
        raise AuthenticationFailed("Invalid customer session.")
    return customer, session


class CustomerAuthentication(BaseAuthentication):
    def authenticate_header(self, request):
        return "Customer"

    def authenticate(self, request):
        header = get_authorization_header(request).split()
        if not header:
            return None
        if len(header) != 2 or header[0].lower() != b"customer":
            raise AuthenticationFailed("Customer authorization required.")
        raw = header[1].decode("ascii", errors="replace")
        if not _is_session_token(raw):
            raise AuthenticationFailed("Invalid customer session.")
        session = CustomerSession.objects.select_related("customer").filter(
            access_hash=digest(raw), revoked_at__isnull=True, access_expires_at__gt=timezone.now(),
        ).first()
        if session is None or not _may_authenticate(session.customer):
            raise AuthenticationFailed("Invalid customer session.")
        return session.customer, session
