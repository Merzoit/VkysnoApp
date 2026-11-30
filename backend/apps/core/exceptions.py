from __future__ import annotations

from rest_framework import status
from rest_framework.response import Response
from rest_framework.views import exception_handler


def custom_exception_handler(exc, context):
    response = exception_handler(exc, context)
    if response is None:
        return None

    detail = response.data
    message = "Request failed"
    details: dict | list | str | None = detail

    if isinstance(detail, dict):
        if "detail" in detail and len(detail) == 1:
            message = str(detail["detail"])
            details = None
        elif "non_field_errors" in detail:
            message = "; ".join(str(item) for item in detail["non_field_errors"])
    elif isinstance(detail, list) and detail:
        message = str(detail[0])
        details = detail

    code = getattr(exc, "default_code", None) or status.HTTP_400_BAD_REQUEST
    if isinstance(code, int):
        code = status.HTTP_400_BAD_REQUEST
    code = str(code).upper()

    payload = {
        "error": {
            "code": code,
            "message": message,
            "details": details if details not in (None, {}) else {},
        }
    }
    return Response(payload, status=response.status_code)
