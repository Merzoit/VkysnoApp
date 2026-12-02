import logging

from django.apps import AppConfig

from .logging import CustomerAccessLogFilter


class CustomersConfig(AppConfig):
    name = "apps.customers"

    def ready(self):
        for name in ("uvicorn.access", "django.server"):
            logging.getLogger(name).addFilter(CustomerAccessLogFilter())
