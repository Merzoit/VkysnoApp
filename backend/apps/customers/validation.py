import base64
import binascii
import re

from django.core.exceptions import ValidationError
from django.utils import timezone


def normalize_phone(value):
    if not re.fullmatch(r"\+?[0-9 ()-]+", value):
        raise ValidationError("Enter a valid phone number.")
    digits = re.sub(r"[ ()-]", "", value)
    if not digits.startswith("+"):
        if len(digits) == 10:
            digits = "+7" + digits
        elif len(digits) == 11 and digits[0] in "78":
            digits = "+7" + digits[1:]
    if not re.fullmatch(r"\+[1-9][0-9]{7,14}", digits):
        raise ValidationError("Enter a valid phone number in international format.")
    return digits


def validate_birth_date(value):
    if value > timezone.localdate():
        raise ValidationError("Birth date cannot be in the future.")


def validate_qr(value):
    if not re.fullmatch(r"[A-Za-z0-9_-]{43,86}", value):
        raise ValidationError("Invalid QR token format.")
    try:
        raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    except binascii.Error:
        raise ValidationError("Invalid QR token format.") from None
    if not 32 <= len(raw) <= 64 or base64.urlsafe_b64encode(raw).decode().rstrip("=") != value:
        raise ValidationError("Invalid QR token format.")
