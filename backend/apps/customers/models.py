import uuid

from django.conf import settings
from django.db import models
from django.db.models import Q
from django.utils import timezone


class CustomerStatus(models.TextChoices):
    ACTIVE = "ACTIVE"
    BLOCKED = "BLOCKED"
    PENDING_DELETION = "PENDING_DELETION"
    DELETED = "DELETED"


class CustomerSource(models.TextChoices):
    POS = "POS"
    WEBSITE = "WEBSITE"
    MOBILE_APP = "MOBILE_APP"


class Customer(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    first_name = models.CharField(max_length=128)
    last_name = models.CharField(max_length=128, blank=True)
    phone = models.CharField(max_length=16, db_index=True)
    phone_verified = models.BooleanField(default=False)
    birth_date = models.DateField(null=True)
    email = models.EmailField(blank=True)
    email_verified = models.BooleanField(default=False)
    status = models.CharField(max_length=16, choices=CustomerStatus.choices, default=CustomerStatus.ACTIVE)
    registration_source = models.CharField(max_length=16, choices=CustomerSource.choices)
    local_id = models.UUIDField(null=True, unique=True)
    registration_device = models.ForeignKey("devices.Device", null=True, on_delete=models.SET_NULL)
    marketing_consent = models.BooleanField(default=False)
    marketing_consent_updated_at = models.DateTimeField(null=True)
    blocked_at = models.DateTimeField(null=True)
    blocked_by = models.ForeignKey(settings.AUTH_USER_MODEL, null=True, on_delete=models.SET_NULL)
    block_reason = models.CharField(max_length=255, blank=True)
    block_until = models.DateTimeField(null=True)
    created_at = models.DateTimeField(auto_now_add=True)
    updated_at = models.DateTimeField(auto_now=True)

    @property
    def is_authenticated(self):
        return True

    class Meta:
        constraints = [
            models.UniqueConstraint(fields=["phone"], condition=Q(phone_verified=True),
                                    name="customer_verified_phone_unique"),
            models.CheckConstraint(
                condition=Q(status=CustomerStatus.DELETED) | Q(birth_date__isnull=False),
                name="customer_live_birth_date_required",
            ),
        ]


class QRStatus(models.TextChoices):
    ACTIVE = "ACTIVE"
    REVOKED = "REVOKED"


class CustomerQRToken(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    customer = models.ForeignKey(Customer, on_delete=models.PROTECT, related_name="qr_tokens")
    token_hash = models.CharField(max_length=64, unique=True)
    encrypted_token = models.BinaryField(null=True, editable=False)
    status = models.CharField(max_length=8, choices=QRStatus.choices, default=QRStatus.ACTIVE)
    created_at = models.DateTimeField(auto_now_add=True)
    revoked_at = models.DateTimeField(null=True)
    revoked_reason = models.CharField(max_length=32, blank=True)
    created_by = models.ForeignKey(settings.AUTH_USER_MODEL, null=True, on_delete=models.SET_NULL)

    class Meta:
        constraints = [
            models.UniqueConstraint(fields=["customer"], condition=Q(status=QRStatus.ACTIVE),
                                    name="customer_single_active_qr"),
        ]


class CustomerSession(models.Model):
    customer = models.ForeignKey(Customer, on_delete=models.PROTECT, related_name="sessions")
    access_hash = models.CharField(max_length=64, unique=True)
    refresh_hash = models.CharField(max_length=64, unique=True)
    access_expires_at = models.DateTimeField()
    refresh_expires_at = models.DateTimeField()
    phone_confirmed_at = models.DateTimeField()
    qr_confirmed_at = models.DateTimeField(null=True)
    revoked_at = models.DateTimeField(null=True)


class ConsentKind(models.TextChoices):
    PERSONAL_DATA = "PERSONAL_DATA"
    MARKETING = "MARKETING"


class CustomerConsent(models.Model):
    customer = models.ForeignKey(Customer, on_delete=models.PROTECT, related_name="consents")
    kind = models.CharField(max_length=16, choices=ConsentKind.choices)
    version = models.CharField(max_length=64, blank=True)
    accepted = models.BooleanField()
    source = models.CharField(max_length=16, choices=CustomerSource.choices)
    operator = models.ForeignKey(settings.AUTH_USER_MODEL, null=True, on_delete=models.SET_NULL)
    accepted_at = models.DateTimeField(default=timezone.now)
    recorded_at = models.DateTimeField(auto_now_add=True)


class RequestStatus(models.TextChoices):
    PENDING = "PENDING"
    RESOLVED = "RESOLVED"
    REJECTED = "REJECTED"
    CANCELLED = "CANCELLED"


class CustomerDeletionRequest(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    customer = models.ForeignKey(Customer, on_delete=models.PROTECT, related_name="deletion_requests")
    status = models.CharField(max_length=16, choices=RequestStatus.choices, default=RequestStatus.PENDING)
    created_at = models.DateTimeField(auto_now_add=True)
    resolved_at = models.DateTimeField(null=True)
    resolved_by = models.ForeignKey(settings.AUTH_USER_MODEL, null=True, on_delete=models.SET_NULL)
    rejection_reason = models.CharField(max_length=255, blank=True)

    class Meta:
        constraints = [
            models.UniqueConstraint(fields=["customer"], condition=Q(status=RequestStatus.PENDING),
                                    name="customer_single_pending_deletion"),
        ]


class CustomerMatchRequest(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    local_id = models.UUIDField(unique=True)
    customer = models.ForeignKey(Customer, on_delete=models.PROTECT, related_name="match_requests")
    device = models.ForeignKey("devices.Device", null=True, on_delete=models.SET_NULL)
    reserved_qr_hash = models.CharField(max_length=64, unique=True)
    consent_version = models.CharField(max_length=64)
    consent_source = models.CharField(max_length=16, choices=CustomerSource.choices)
    consent_accepted_at = models.DateTimeField()
    consent_operator = models.ForeignKey(settings.AUTH_USER_MODEL, null=True, on_delete=models.SET_NULL)
    marketing_consent = models.BooleanField(null=True)
    status = models.CharField(max_length=16, choices=RequestStatus.choices, default=RequestStatus.PENDING)
    created_at = models.DateTimeField(auto_now_add=True)
    resolved_at = models.DateTimeField(null=True)


class CustomerOperation(models.Model):
    id = models.UUIDField(primary_key=True, editable=False)
    request_hash = models.CharField(max_length=64)
    device = models.ForeignKey("devices.Device", null=True, on_delete=models.SET_NULL)
    customer = models.ForeignKey(Customer, null=True, on_delete=models.PROTECT)
    match = models.ForeignKey(CustomerMatchRequest, null=True, on_delete=models.PROTECT)
    issued_qr = models.ForeignKey(CustomerQRToken, null=True, on_delete=models.PROTECT)
    created_at = models.DateTimeField(auto_now_add=True)
