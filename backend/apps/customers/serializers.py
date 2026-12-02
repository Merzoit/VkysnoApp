from django.utils import timezone
from rest_framework import serializers

from .models import Customer, CustomerSource
from .validation import normalize_phone, validate_birth_date, validate_qr


class StrictSerializer(serializers.Serializer):
    def to_internal_value(self, data):
        if isinstance(data, dict) and set(data) - set(self.fields):
            raise serializers.ValidationError({"non_field_errors": ["Request contains unsupported fields."]})
        return super().to_internal_value(data)


class QRInput(StrictSerializer):
    qr_token = serializers.CharField(max_length=86, trim_whitespace=False, validators=[validate_qr])


class RegisterInput(StrictSerializer):
    first_name = serializers.CharField(max_length=128)
    last_name = serializers.CharField(max_length=128, required=False, allow_blank=True)
    phone = serializers.CharField(max_length=40)
    birth_date = serializers.DateField(validators=[validate_birth_date])
    email = serializers.EmailField(required=False, allow_blank=True)
    qr_token = serializers.CharField(max_length=86, trim_whitespace=False, validators=[validate_qr], required=False)
    registration_source = serializers.ChoiceField(choices=CustomerSource.choices)
    local_id = serializers.UUIDField(required=False)
    consent_version = serializers.CharField(max_length=64)
    consent_source = serializers.ChoiceField(choices=CustomerSource.choices)
    consent_accepted = serializers.BooleanField(default=True)
    consent_accepted_at = serializers.DateTimeField(required=False)
    marketing_consent = serializers.BooleanField(required=False)

    def validate_phone(self, value):
        return normalize_phone(value)

    def validate(self, data):
        if not data["consent_accepted"] or data["consent_source"] != data["registration_source"]:
            raise serializers.ValidationError("Accept the applicable personal-data consent.")
        if data.get("consent_accepted_at") and (
            not data.get("local_id") or data["consent_accepted_at"] > timezone.now()
        ):
            raise serializers.ValidationError({"consent_accepted_at": "Invalid offline consent time."})
        return data


class POSRegisterInput(RegisterInput):
    operation_id = serializers.UUIDField(required=False)


class ProfileInput(StrictSerializer):
    first_name = serializers.CharField(max_length=128, required=False)
    last_name = serializers.CharField(max_length=128, required=False, allow_blank=True)
    birth_date = serializers.DateField(required=False, validators=[validate_birth_date])
    email = serializers.EmailField(required=False, allow_blank=True)


class UpdateInput(ProfileInput):
    customer_id = serializers.UUIDField(required=False)
    local_id = serializers.UUIDField(required=False)
    marketing_consent = serializers.BooleanField(required=False)

    def validate(self, data):
        if bool(data.get("customer_id")) == bool(data.get("local_id")):
            raise serializers.ValidationError("Specify exactly one customer identifier.")
        return data


class SyncInput(StrictSerializer):
    operation_id = serializers.UUIDField()
    type = serializers.ChoiceField(choices=("REGISTER", "UPDATE"))
    payload = serializers.DictField()

    def validate(self, data):
        serializer = (RegisterInput if data["type"] == "REGISTER" else UpdateInput)(data=data["payload"])
        serializer.is_valid(raise_exception=True)
        payload = serializer.validated_data
        if data["type"] == "REGISTER" and (
            payload["registration_source"] != CustomerSource.POS or not payload.get("local_id") or not payload.get("qr_token")
        ):
            raise serializers.ValidationError("Offline registration requires POS, local_id and qr_token.")
        data["payload"] = payload
        return data


class LookupInput(StrictSerializer):
    qr_token = serializers.CharField(max_length=86, trim_whitespace=False, validators=[validate_qr], required=False)
    phone = serializers.CharField(max_length=40, required=False)

    def validate_phone(self, value):
        return normalize_phone(value)

    def validate(self, data):
        if len(data) != 1:
            raise serializers.ValidationError("Specify one QR token or phone number.")
        return data


class CustomerProfile(serializers.ModelSerializer):
    class Meta:
        model = Customer
        fields = (
            "id", "first_name", "last_name", "phone", "phone_verified", "birth_date",
            "email", "email_verified", "status", "marketing_consent", "marketing_consent_updated_at",
        )


class CustomerSummary(serializers.ModelSerializer):
    class Meta:
        model = Customer
        fields = ("id", "first_name", "last_name", "status")


class RefreshInput(StrictSerializer):
    refresh = serializers.CharField(max_length=86, trim_whitespace=False)


class MarketingInput(StrictSerializer):
    accepted = serializers.BooleanField()
    source = serializers.ChoiceField(choices=(CustomerSource.WEBSITE, CustomerSource.MOBILE_APP))


class BlockInput(StrictSerializer):
    reason = serializers.CharField(max_length=255)
    until = serializers.DateTimeField(required=False, allow_null=True)


class DeletionReviewInput(StrictSerializer):
    approve = serializers.BooleanField()
    reason = serializers.CharField(max_length=255, required=False, allow_blank=True)
