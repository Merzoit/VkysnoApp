from __future__ import annotations

from rest_framework import status
from rest_framework.response import Response
from rest_framework.views import APIView

from apps.kitchen.exceptions import KitchenDomainError
from apps.kitchen.permissions import IsKitchenWithStationDevice
from apps.kitchen.serializers import KitchenStatusUpdateSerializer, KitchenTaskSerializer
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
    """List KitchenTasks for the device's station (key remains kitchen/orders/)."""

    permission_classes = [IsKitchenWithStationDevice]

    def get(self, request):
        try:
            station, qs = KitchenStatusService().list_tasks(
                device=request.device,
                status=request.query_params.get("status"),
            )
        except KitchenDomainError as exc:
            return _error_response(exc)
        return Response(
            {
                "station": station.code,
                "items": KitchenTaskSerializer(qs, many=True).data,
            }
        )


class KitchenItemDetailView(APIView):
    """
    Detail by KitchenTask id or OrderItem id (station-scoped).

    Multi-station: OrderItem id resolves only the task for this device's station.
    """

    permission_classes = [IsKitchenWithStationDevice]

    def get(self, request, item_id):
        try:
            task = KitchenStatusService().get_task(item_id, device=request.device)
        except KitchenDomainError as exc:
            return _error_response(exc)
        return Response(KitchenTaskSerializer(task).data)


class KitchenItemStatusView(APIView):
    permission_classes = [IsKitchenWithStationDevice]

    def post(self, request, item_id):
        serializer = KitchenStatusUpdateSerializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        try:
            task = KitchenStatusService().update_status(
                item_id,
                status=serializer.validated_data["status"],
                operation_id=serializer.validated_data["operation_id"],
                user=request.user,
                device=request.device,
            )
        except KitchenDomainError as exc:
            return _error_response(exc)
        return Response(KitchenTaskSerializer(task).data, status=status.HTTP_200_OK)


class KitchenTaskDetailView(KitchenItemDetailView):
    """Explicit /tasks/<task_id>/ alias."""

    def get(self, request, task_id):
        return super().get(request, task_id)


class KitchenTaskStatusView(KitchenItemStatusView):
    """Explicit /tasks/<task_id>/status/ alias."""

    def post(self, request, task_id):
        return super().post(request, task_id)
