import base64
import binascii
import hashlib
import secrets

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from django.conf import settings

from .errors import CustomerError


def _cipher():
    try:
        encoded = settings.CUSTOMER_QR_ENCRYPTION_KEY or ""
        key = base64.b64decode(encoded + "=" * (-len(encoded) % 4), altchars=b"-_", validate=True)
        if len(key) != 32:
            raise ValueError
    except (ValueError, binascii.Error):
        raise CustomerError("QR_STORAGE_UNAVAILABLE", "QR storage is unavailable.", 503) from None
    return AESGCM(key)


def _context(customer_id, token_hash):
    return f"vkysno:customer-qr:v1:{customer_id}:{token_hash}".encode()


def encrypt_qr(raw, customer_id, token_hash):
    cipher = _cipher()
    nonce = secrets.token_bytes(12)
    return b"\x01" + nonce + cipher.encrypt(nonce, raw.encode(), _context(customer_id, token_hash))


def decrypt_qr(token):
    if token.encrypted_token is None:
        raise CustomerError("QR_DISPLAY_UNAVAILABLE", "The original QR is unavailable for display.", 409)
    envelope = bytes(token.encrypted_token)
    cipher = _cipher()
    try:
        if envelope[:1] != b"\x01" or len(envelope) < 30:
            raise ValueError
        raw = cipher.decrypt(envelope[1:13], envelope[13:], _context(token.customer_id, token.token_hash))
        if not secrets.compare_digest(hashlib.sha256(raw).hexdigest(), token.token_hash):
            raise ValueError
        return raw.decode("ascii")
    except (InvalidTag, ValueError):
        raise CustomerError("QR_STORAGE_UNAVAILABLE", "QR storage is unavailable.", 503) from None
