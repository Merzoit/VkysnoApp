from django.db import transaction
from django.db.models import Count, Max, Min, Sum
from django.utils import timezone
from django.utils.decorators import method_decorator
from django.views.decorators.cache import never_cache
from rest_framework import serializers
from rest_framework.pagination import PageNumberPagination
from rest_framework.permissions import AllowAny, BasePermission, IsAuthenticated
from rest_framework.response import Response
from rest_framework.views import APIView
from rest_framework_simplejwt.authentication import JWTAuthentication

from apps.accounts.models import RoleCode
from apps.devices.models import DeviceType
from apps.orders.models import Order
from apps.orders.permissions import IsOperatorWithDevice

from .authentication import CustomerAuthentication, QR_REAUTH_AGE, lock_session, refresh_session
from .errors import CustomerError
from .identity import (
    change_profile, digest, get_locked_customer, local_identity, register_customer, require_active,
    rotate_qr, set_marketing, sync_customer,
)
from .lifecycle import cancel_deletion, clear_block, request_deletion, review_deletion, set_block
from .models import (
    Customer, CustomerDeletionRequest, CustomerMatchRequest, CustomerOperation, CustomerQRToken, CustomerSource,
    CustomerStatus, QRStatus, RequestStatus,
)
from .qr_storage import decrypt_qr
from .purchases import paid_purchases
from .serializers import (
    BlockInput, CustomerProfile, CustomerSummary, DeletionReviewInput, LookupInput,
    MarketingInput, POSRegisterInput, ProfileInput, QRInput, RefreshInput, SyncInput,
)
from .throttling import CustomerNetworkThrottle, CustomerPOSThrottle


def validated(serializer, data):
    form = serializer(data=data)
    form.is_valid(raise_exception=True)
    return form.validated_data


class CustomerPOSPermission(IsOperatorWithDevice):
    def has_permission(self, request, view):
        return super().has_permission(request, view) and request.device.device_type == DeviceType.OPERATOR


class CustomerAdminPermission(BasePermission):
    def has_permission(self, request, view):
        return getattr(request.user, "role_code", None) == RoleCode.ADMIN


@method_decorator(never_cache, name="dispatch")
class CustomerEndpoint(APIView):
    throttle_classes = [CustomerNetworkThrottle]

    def handle_exception(self, exc):
        response = super().handle_exception(exc)
        if getattr(exc, "wait", None) is not None:
            response["Retry-After"] = str(exc.wait)
        if getattr(exc, "auth_header", None):
            response["WWW-Authenticate"] = exc.auth_header
        return response


class POSCustomerEndpoint(CustomerEndpoint):
    permission_classes = [CustomerPOSPermission]
    throttle_classes = [CustomerNetworkThrottle, CustomerPOSThrottle]


class AdminCustomerEndpoint(CustomerEndpoint):
    permission_classes = [CustomerAdminPermission]
    authentication_classes = [JWTAuthentication]


class PrivateCustomerEndpoint(CustomerEndpoint):
    permission_classes = [IsAuthenticated]
    authentication_classes = [CustomerAuthentication]


def _sync_response(customer, match, *, created=False, qr_token=None, observed_qr=None):
    if customer is None:
        return Response({
            "error": {
                "code": "CUSTOMER_MATCH_REQUIRED", "message": "Phone ownership must be confirmed.",
                "details": {"match_id": str(match.pk), "status": match.status},
            },
        }, status=409)
    tokens = customer.qr_tokens
    if observed_qr:
        tokens = tokens.filter(token_hash=digest(observed_qr))
    token_status = tokens.order_by("status").values_list("status", flat=True).first()
    if observed_qr and match is not None and token_status is None:
        token_status = QRStatus.REVOKED
    data = {
        "id": customer.pk, "status": customer.status,
        "phone_verified": customer.phone_verified, "email_verified": customer.email_verified,
        "qr_status": token_status, "qr_valid": customer.status == CustomerStatus.ACTIVE and token_status == QRStatus.ACTIVE,
    }
    if qr_token is not None:
        data["qr_token"] = qr_token
    return Response(data, status=201 if created else 200)


class RegisterView(POSCustomerEndpoint):
    permission_classes = [AllowAny]

    @transaction.atomic
    def post(self, request):
        data = validated(POSRegisterInput, request.data)
        if data["registration_source"] != CustomerSource.POS:
            raise CustomerError("SMS_VERIFICATION_REQUIRED", "Confirm phone ownership to continue.", 409)
        if not CustomerPOSPermission().has_permission(request, self):
            self.permission_denied(request, message=CustomerPOSPermission.message)
        operation_id = data.pop("operation_id", None)
        if operation_id is None:
            customer, match, raw = register_customer(data, actor=request.user, device=request.device)
        else:
            customer, match = sync_customer(
                operation_id, "POS_REGISTER", data, actor=request.user, device=request.device,
            )
            raw = None
            if customer is not None and customer.status == CustomerStatus.ACTIVE and not data.get("qr_token"):
                original_id = CustomerOperation.objects.values_list("issued_qr_id", flat=True).get(pk=operation_id)
                original = customer.qr_tokens.filter(pk=original_id).first()
                if original is not None and original.status == QRStatus.ACTIVE:
                    raw = decrypt_qr(original)
        return _sync_response(
            customer, match, created=True, qr_token=raw if not data.get("qr_token") else None,
            observed_qr=data.get("qr_token"),
        )


class SyncView(POSCustomerEndpoint):
    @transaction.atomic
    def post(self, request):
        data = validated(SyncInput, request.data)
        customer, match = sync_customer(
            data["operation_id"], data["type"], data["payload"], actor=request.user, device=request.device,
        )
        return _sync_response(customer, match, observed_qr=data["payload"].get("qr_token"))


def _verify_qr(raw_token):
    token_hash = digest(raw_token)
    token = CustomerQRToken.objects.filter(token_hash=token_hash).first()
    if token is None:
        return {
            "exists": CustomerMatchRequest.objects.filter(reserved_qr_hash=token_hash).exists(),
            "valid": False, "customer_status": None,
        }
    customer = get_locked_customer(token.customer_id)
    token.refresh_from_db(fields=["status"])
    valid = customer.status == CustomerStatus.ACTIVE and token.status == QRStatus.ACTIVE
    result = {"exists": True, "valid": valid, "customer_status": customer.status}
    if valid:
        result["customer"] = CustomerSummary(customer).data
    return result


class QRVerifyView(POSCustomerEndpoint):
    @transaction.atomic
    def post(self, request):
        data = validated(QRInput, request.data)
        return Response(_verify_qr(data["qr_token"]))


def _lookup_filters(request):
    data = request.query_params.copy()
    if "X-Customer-QR" in request.headers and "qr_token" not in data:
        data["qr_token"] = request.headers["X-Customer-QR"]
    return validated(LookupInput, data)


def _phone_customer(phone):
    rows = Customer.objects.filter(phone=phone).order_by("-phone_verified", "pk")
    candidates = list(rows.values_list("pk", "phone_verified")[:2])
    if candidates:
        pk, verified = candidates[0]
        if not verified and len(candidates) > 1:
            raise CustomerError("CUSTOMER_MATCH_REQUIRED", "Use the customer QR to identify this account.")
        customer = get_locked_customer(pk)
        if customer.phone == phone:
            return customer
    raise CustomerError("NOT_FOUND", "Customer not found.", 404)


class LookupView(POSCustomerEndpoint):
    @transaction.atomic
    def get(self, request):
        filters = _lookup_filters(request)
        if "qr_token" in filters:
            result = _verify_qr(filters["qr_token"])
            if result["valid"]:
                return Response(result["customer"])
            if result["customer_status"] not in (None, CustomerStatus.ACTIVE):
                return Response({"status": result["customer_status"]})
            raise CustomerError("NOT_FOUND", "Customer not found.", 404)
        customer = _phone_customer(filters["phone"])
        if customer.status == CustomerStatus.ACTIVE:
            return Response(CustomerSummary(customer).data)
        return Response({"status": customer.status})


def _display_qr(customer):
    require_active(customer)
    token = customer.qr_tokens.filter(status=QRStatus.ACTIVE).first()
    if token is None:
        raise CustomerError("NOT_FOUND", "Active QR not found.", 404)
    return Response({"qr_token": decrypt_qr(token)})


class OwnQRView(PrivateCustomerEndpoint):
    @transaction.atomic
    def get(self, request):
        customer, _ = lock_session(request)
        return _display_qr(customer)


class POSQRView(POSCustomerEndpoint):
    @transaction.atomic
    def get(self, request):
        if "local_id" in request.query_params:
            if set(request.query_params) != {"local_id"} or "X-Customer-QR" in request.headers:
                raise serializers.ValidationError("Specify only one customer identifier.")
            local_id = serializers.UUIDField().run_validation(request.query_params["local_id"])
            customer_id, match = local_identity(local_id, request.device)
            if customer_id is None or (match is not None and match.status != RequestStatus.RESOLVED):
                raise CustomerError("NOT_FOUND", "Customer not found.", 404)
            customer = get_locked_customer(customer_id)
            response = _display_qr(customer)
            response.data["id"] = customer.pk
            return response
        filters = _lookup_filters(request)
        if "phone" in filters:
            return _display_qr(_phone_customer(filters["phone"]))
        result = _verify_qr(filters["qr_token"])
        if result["valid"]:
            return _display_qr(get_locked_customer(result["customer"]["id"]))
        raise CustomerError("NOT_FOUND", "Active QR not found.", 404)


class ProfileView(PrivateCustomerEndpoint):
    @transaction.atomic
    def get(self, request):
        customer, _ = lock_session(request)
        return Response(CustomerProfile(customer).data)

    @transaction.atomic
    def patch(self, request):
        data = validated(ProfileInput, request.data)
        customer, _ = lock_session(request)
        change_profile(customer, data)
        return Response(CustomerProfile(customer).data)


class RefreshView(CustomerEndpoint):
    permission_classes = [AllowAny]
    authentication_classes = []

    def get_authenticate_header(self, request):
        return "Customer"

    def post(self, request):
        data = validated(RefreshInput, request.data)
        return Response(refresh_session(data["refresh"]))


class RotateQRView(PrivateCustomerEndpoint):
    @transaction.atomic
    def post(self, request):
        customer, session = lock_session(request)
        if session.qr_confirmed_at is None or timezone.now() - session.qr_confirmed_at > QR_REAUTH_AGE:
            raise CustomerError("SMS_VERIFICATION_REQUIRED", "Confirm phone ownership again.", 403)
        result = rotate_qr(customer)
        session.qr_confirmed_at = None
        session.save(update_fields=["qr_confirmed_at"])
        return Response({"qr_token": result})


class AdminRotateQRView(AdminCustomerEndpoint):
    @transaction.atomic
    def post(self, request, customer_id):
        customer = get_locked_customer(customer_id)
        return Response({"qr_token": rotate_qr(customer, actor=request.user)})


class BlockView(AdminCustomerEndpoint):
    def post(self, request, customer_id):
        data = validated(BlockInput, request.data)
        customer = set_block(customer_id, actor=request.user, reason=data["reason"], until=data.get("until"))
        return Response({"id": customer.pk, "status": customer.status})


class UnblockView(AdminCustomerEndpoint):
    def post(self, request, customer_id):
        customer = clear_block(customer_id, actor=request.user)
        return Response({"id": customer.pk, "status": customer.status})


class MarketingView(PrivateCustomerEndpoint):
    @transaction.atomic
    def post(self, request):
        data = validated(MarketingInput, request.data)
        customer, _ = lock_session(request)
        require_active(customer)
        set_marketing(customer, data["accepted"], data["source"])
        return Response({"marketing_consent": customer.marketing_consent})


def _deletion_response(deletion, *, status=200):
    return Response({
        "id": deletion.pk, "status": deletion.status, "created_at": deletion.created_at,
        "resolved_at": deletion.resolved_at,
    }, status=status)


class DeletionView(PrivateCustomerEndpoint):
    @transaction.atomic
    def post(self, request):
        customer, _ = lock_session(request)
        return _deletion_response(request_deletion(customer), status=201)


class CancelDeletionView(PrivateCustomerEndpoint):
    @transaction.atomic
    def post(self, request, deletion_id):
        customer, _ = lock_session(request)
        return _deletion_response(cancel_deletion(customer, deletion_id))


class ReviewDeletionView(AdminCustomerEndpoint):
    def post(self, request, customer_id, deletion_id):
        data = validated(DeletionReviewInput, request.data)
        deletion = review_deletion(customer_id, deletion_id, actor=request.user, **data)
        return _deletion_response(deletion)


class PendingDeletionsView(AdminCustomerEndpoint):
    def get(self, request):
        requests = CustomerDeletionRequest.objects.filter(status=RequestStatus.PENDING).order_by("created_at", "pk")
        pagination = PageNumberPagination()
        pagination.page_size = 25
        page = pagination.paginate_queryset(requests.values("id", "customer_id", "created_at", "status"), request)
        return pagination.get_paginated_response(page)


class CustomerOrderSummary(serializers.ModelSerializer):
    class Meta:
        model = Order
        fields = ("id", "number", "created_at", "total", "payment_status", "cooking_status")


class MyOrdersView(PrivateCustomerEndpoint):
    @transaction.atomic
    def get(self, request):
        customer, _ = lock_session(request)
        require_active(customer)
        orders = paid_purchases(Order.objects.filter(customer=customer))
        totals = orders.aggregate(
            count=Count("pk"), total=Sum("total", default=0),
            first_order_at=Min("created_at"), last_order_at=Max("created_at"),
        )
        pagination = PageNumberPagination()
        pagination.page_size = 25
        page = pagination.paginate_queryset(orders.order_by("-created_at", "-pk"), request)
        result = pagination.get_paginated_response(CustomerOrderSummary(page, many=True).data)
        result.data["purchases"] = totals
        return result
