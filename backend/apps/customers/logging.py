import logging
import re

from django.http import JsonResponse
from django.utils.cache import add_never_cache_headers

CUSTOMER_PATH = re.compile(r"^/api/v1/(?:panel/)?customers(?:/|$)")


class CustomerAccessLogFilter(logging.Filter):
    def filter(self, record):
        args = record.args
        if isinstance(args, tuple) and len(args) == 5 and record.name == "uvicorn.access":
            path = args[2]
            if isinstance(path, str) and CUSTOMER_PATH.match(path.partition("?")[0]):
                record.args = (*args[:2], path.partition("?")[0], *args[3:])
        if isinstance(args, tuple) and args and record.name == "django.server" and isinstance(args[0], str):
            parts = args[0].split(" ", 2)
            if len(parts) == 3 and CUSTOMER_PATH.match(parts[1].partition("?")[0]):
                record.args = (" ".join((parts[0], parts[1].partition("?")[0], parts[2])), *args[1:])
        return True


class CustomerErrorMiddleware:
    def __init__(self, get_response):
        self.get_response = get_response

    def __call__(self, request):
        return self.get_response(request)

    def process_exception(self, request, exception):
        if not CUSTOMER_PATH.match(request.path):
            return None
        # Exception messages and tracebacks can contain request data or SQL parameters.
        logging.getLogger(__name__).error("Customer API %s failed: %s", request.path, type(exception).__name__)
        response = JsonResponse({"error": {
            "code": "INTERNAL_ERROR", "message": "Customer operation failed.", "details": {},
        }}, status=500)
        add_never_cache_headers(response)
        return response
