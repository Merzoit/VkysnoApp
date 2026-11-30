from __future__ import annotations

from rest_framework import status
from rest_framework.response import Response
from rest_framework.views import APIView

from apps.kitchen.exceptions import KitchenDomainError
from apps.kitchen.permissions import IsKitchenWithStationDevice
from apps.kitchen.serializers import KitchenItemSerializer, KitchenStatusUpdateSerializer
from apps.kitchen.services.status import KitchenStatusService


def _error_response(exc: KitchenDomainError) -> Response:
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


class KitchenOrderItemsView(APIView):
    permission_classes = [IsKitchenWithStationDevice]

    def get(self, request):
        try:
            station, qs = KitchenStatusService().list_items(
                device=request.device,
                status=request.query_params.get("status"),
            )
        except KitchenDomainError as exc:
            return _error_response(exc)
        return Response(
            {
                "station": station.code,
                "items": KitchenItemSerializer(qs, many=True).data,
            }
        )


class KitchenItemDetailView(APIView):
    permission_classes = [IsKitchenWithStationDevice]

    def get(self, request, item_id):
        try:
            item = KitchenStatusService().get_item(item_id, device=request.device)
        except KitchenDomainError as exc:
            return _error_response(exc)
        return Response(KitchenItemSerializer(item).data)


class KitchenItemStatusView(APIView):
    permission_classes = [IsKitchenWithStationDevice]

    def post(self, request, item_id):
        serializer = KitchenStatusUpdateSerializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        try:
            item = KitchenStatusService().update_status(
                item_id,
                status=serializer.validated_data["status"],
                operation_id=serializer.validated_data["operation_id"],
                user=request.user,
                device=request.device,
            )
        except KitchenDomainError as exc:
            return _error_response(exc)
        return Response(KitchenItemSerializer(item).data, status=status.HTTP_200_OK)
