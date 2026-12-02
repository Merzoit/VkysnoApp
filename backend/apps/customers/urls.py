from django.urls import path

from . import views

urlpatterns = [
    path("register/", views.RegisterView.as_view(), name="customer-register"),
    path("sync/", views.SyncView.as_view(), name="customer-sync"),
    path("lookup/", views.LookupView.as_view(), name="customer-lookup"),
    path("qr/verify/", views.QRVerifyView.as_view(), name="customer-qr-verify"),
    path("qr/display/", views.POSQRView.as_view(), name="customer-pos-qr-display"),
    path("auth/refresh/", views.RefreshView.as_view(), name="customer-refresh"),
    path("me/", views.ProfileView.as_view(), name="customer-me"),
    path("me/qr/", views.OwnQRView.as_view(), name="customer-own-qr"),
    path("me/qr/rotate/", views.RotateQRView.as_view(), name="customer-rotate-qr"),
    path("me/marketing-consent/", views.MarketingView.as_view(), name="customer-marketing"),
    path("me/orders/", views.MyOrdersView.as_view(), name="customer-orders"),
    path("me/deletion/", views.DeletionView.as_view(), name="customer-deletion"),
    path("me/deletion/<uuid:deletion_id>/cancel/", views.CancelDeletionView.as_view(), name="customer-cancel-deletion"),
]

admin_patterns = [
    path("deletion-requests/", views.PendingDeletionsView.as_view(), name="customer-admin-pending-deletions"),
    path("<uuid:customer_id>/qr/rotate/", views.AdminRotateQRView.as_view(), name="customer-admin-rotate-qr"),
    path("<uuid:customer_id>/block/", views.BlockView.as_view(), name="customer-admin-block"),
    path("<uuid:customer_id>/unblock/", views.UnblockView.as_view(), name="customer-admin-unblock"),
    path("<uuid:customer_id>/deletion/<uuid:deletion_id>/review/", views.ReviewDeletionView.as_view(),
         name="customer-admin-review-deletion"),
]
