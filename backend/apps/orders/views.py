from __future__ import annotations

from rest_framework import status
from rest_framework.response import Response
from rest_framework.views import APIView

from apps.orders.exceptions import OrderDomainError
from apps.orders.permissions import IsOperatorWithDevice
from apps.orders.serializers import (
    ConfirmPaymentSerializer,
    CreateOrderSerializer,
    OrderSerializer,
)
from apps.orders.services.payment import PaymentConfirmationService, parse_paid_at
from apps.orders.services.processing import OrderProcessingService, build_create_command


def _domain_error_response(exc: OrderDomainError) -> Response:
    return Response(
        {
            "error": {
                "code": exc.code,
                "message": exc.message,
                "details": exc.details or {},
            }
        },
        status=exc.status_code,
    )


class OrderListCreateView(APIView):
    permission_classes = [IsOperatorWithDevice]

    def get(self, request):
        orders = OrderProcessingService().list_orders()
        return Response({"orders": OrderSerializer(orders, many=True).data})

    def post(self, request):
        serializer = CreateOrderSerializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        try:
            command = build_create_command(serializer.validated_data)
            order = OrderProcessingService().create(
                command,
                user=request.user,
                device=request.device,
            )
        except OrderDomainError as exc:
            return _domain_error_response(exc)
        except (KeyError, TypeError, ValueError) as exc:
            return Response(
                {
                    "error": {
                        "code": "VALIDATION_ERROR",
                        "message": str(exc),
                        "details": {},
                    }
                },
                status=status.HTTP_400_BAD_REQUEST,
            )
        return Response(OrderSerializer(order).data, status=status.HTTP_201_CREATED)


class OrderDetailView(APIView):
    permission_classes = [IsOperatorWithDevice]

    def get(self, request, order_id):
        try:
            order = OrderProcessingService().get(order_id)
        except OrderDomainError as exc:
            return _domain_error_response(exc)
        return Response(OrderSerializer(order).data)


class OrderCancelView(APIView):
    permission_classes = [IsOperatorWithDevice]

    def post(self, request, order_id):
        try:
            order = OrderProcessingService().cancel(
                order_id,
                user=request.user,
                device=request.device,
            )
        except OrderDomainError as exc:
            return _domain_error_response(exc)
        return Response(OrderSerializer(order).data)


class OrderConfirmPaymentView(APIView):
    permission_classes = [IsOperatorWithDevice]

    def post(self, request, order_id):
        serializer = ConfirmPaymentSerializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        try:
            order = PaymentConfirmationService().confirm(
                order_id,
                operation_id=serializer.validated_data["operation_id"],
                payment_method=serializer.validated_data["payment_method"],
                payment_reference=serializer.validated_data.get("payment_reference") or "",
                paid_at=parse_paid_at(serializer.validated_data.get("paid_at")),
                user=request.user,
                device=request.device,
            )
        except OrderDomainError as exc:
            return _domain_error_response(exc)
        return Response(OrderSerializer(order).data)
