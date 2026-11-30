from django.urls import path

from apps.kitchen.realtime.consumers import KitchenStationConsumer

websocket_urlpatterns = [
    path("ws/v1/kitchen/", KitchenStationConsumer.as_asgi()),
]
