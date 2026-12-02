from io import BytesIO

import segno
from django.contrib import messages
from django.core import signing
from django.db import IntegrityError
from django.db.models import Count, Sum
from django.http import HttpResponse
from django.shortcuts import get_object_or_404, redirect
from django.views.decorators.cache import never_cache
from django.views.decorators.http import require_http_methods, require_POST, require_safe

from apps.core.models import AuditLog
from apps.customers.errors import CustomerError
from apps.customers.identity import edit_customer_by_admin, get_locked_customer, rotate_qr
from apps.customers.lifecycle import clear_block, review_deletion, set_block
from apps.customers.models import Customer, CustomerDeletionRequest, CustomerQRToken, CustomerStatus, QRStatus, RequestStatus
from apps.customers.purchases import paid_purchases
from apps.customers.qr_storage import decrypt_qr
from apps.orders.models import Order

from .access import panel_admin_required
from .customer_forms import (
    BlockCustomerForm, ConfirmationForm, CustomerFilter, CustomerProfileForm,
    DeletionFilter, ReviewDeletionForm, RotateCustomerForm,
)
from .management_views import _page, _render, admin_write

AUDIT_LABELS = {
    "CREATED": "Профиль создан", "UPDATED": "Профиль изменён", "PHONE_CHANGED": "Телефон изменён, сессии отозваны",
    "PHONE_CONFIRMED": "Телефон подтверждён", "CONSENT_RECORDED": "Согласие зафиксировано",
    "QR_REGISTERED": "QR выпущен", "QR_STORAGE_RESTORED": "Восстановлено отображение QR",
    "QR_ROTATED": "QR перевыпущен", "QR_REVOKED": "QR отозван",
    "BLOCKED": "Клиент заблокирован", "UNBLOCKED": "Клиент разблокирован",
    "DELETION_REQUESTED": "Запрошено удаление", "DELETION_CANCELLED": "Запрос отменён",
    "DELETION_APPROVED": "Удаление одобрено, профиль обезличен", "DELETION_REJECTED": "В удалении отказано",
    "MATCH_REQUESTED": "Запрошено сопоставление", "MATCH_RESOLVED": "Сопоставление завершено",
}
AUDIT_FIELDS = {"first_name": "имя", "last_name": "фамилия", "birth_date": "дата рождения", "email": "email", "phone": "телефон"}
ROTATION_SALT = "panel.customer.qr.rotate"


def _audit_rows(customer):
    rows = AuditLog.objects.filter(
        entity_type="customer", entity_id=str(customer.pk),
        action__in=[f"CUSTOMER_{action}" for action in AUDIT_LABELS],
    ).values("action", "created_at", "actor_user__username", "device__name", "payload").order_by("-created_at", "-pk")
    for row in rows:
        action = row["action"].removeprefix("CUSTOMER_")
        payload = row.pop("payload")
        fields = payload.get("fields") if isinstance(payload, dict) and action == "UPDATED" else None
        translated = [label for field, label in AUDIT_FIELDS.items() if isinstance(fields, list) and field in fields]
        row["description"] = AUDIT_LABELS[action] + (f" · {', '.join(translated)}" if translated else "")
        yield row


def _version(customer, qr_id):
    return [str(customer.pk), str(qr_id) if qr_id else None]


def _action_errors(request, form):
    for errors in form.errors.values():
        for error in errors:
            messages.error(request, error)


@never_cache
@require_safe
@panel_admin_required
def customers(request):
    filters = CustomerFilter(request.GET)
    page = _page(request, filters.apply(Customer.objects.all()))
    totals = paid_purchases(Order.objects.filter(customer_id__in=[customer.pk for customer in page])).order_by().values(
        "customer_id",
    ).annotate(count=Count("pk"), total=Sum("total"))
    by_id = {row["customer_id"]: row for row in totals}
    for customer in page:
        customer.purchases = by_id.get(customer.pk, {"count": 0, "total": 0})
    return _render(request, "customers", "Клиенты", "customers", page=page, filters=filters)


@never_cache
@require_safe
@panel_admin_required
def customer_detail(request, pk):
    customer = get_object_or_404(
        Customer.objects.select_related("registration_device", "blocked_by").defer(
            "registration_device__auth_token_hash", "registration_device__meta", "blocked_by__password",
        ),
        pk=pk,
    )
    consents = customer.consents.values(
        "kind", "accepted", "version", "source", "accepted_at", "operator__username",
    ).order_by("-accepted_at", "-pk")
    qr_history = list(customer.qr_tokens.values(
        "id", "status", "created_at", "revoked_at", "revoked_reason", "created_by__username",
    ).order_by("-created_at", "-pk"))
    active_qr = next((token for token in qr_history if token["status"] == QRStatus.ACTIVE), None)
    orders = paid_purchases(customer.orders.all()).order_by("-created_at", "-pk")
    return _render(
        request, "customer_detail", "Карточка клиента", "customers",
        customer=customer, consents=consents, qr_history=qr_history, active_qr=active_qr,
        qr_version=signing.dumps(_version(customer, active_qr["id"] if active_qr else None), salt=ROTATION_SALT),
        page=_page(request, orders), purchases=orders.aggregate(count=Count("pk"), total=Sum("total", default=0)),
        audit_rows=_audit_rows(customer), block_form=BlockCustomerForm(),
    )


@never_cache
@require_http_methods(["GET", "POST"])
@panel_admin_required
@admin_write
def customer_edit(request, pk):
    customer = get_object_or_404(Customer, pk=pk)
    if customer.status not in (CustomerStatus.ACTIVE, CustomerStatus.BLOCKED):
        messages.error(request, "Этот профиль недоступен для редактирования.")
        return redirect("panel:customer", pk=pk)
    form = CustomerProfileForm(request.POST if request.method == "POST" else None, initial={
        name: getattr(customer, name) for name in CustomerProfileForm.base_fields
    })
    if form.is_valid():
        try:
            changed = edit_customer_by_admin(pk, form.cleaned_data, actor=request.user)
        except CustomerError as exc:
            if exc.default_code == "CUSTOMER_SIGN_IN_REQUIRED":
                form.add_error("phone", "Этот номер уже подтверждён у другого клиента.")
            else:
                form.add_error(None, "Профиль недоступен для редактирования.")
        except IntegrityError:
            if Customer.objects.filter(phone=form.cleaned_data["phone"], phone_verified=True).exclude(pk=pk).exists():
                form.add_error("phone", "Этот номер уже подтверждён у другого клиента.")
            else:
                raise
        else:
            if not changed.phone_verified and changed.phone != customer.phone:
                messages.success(request, "Профиль сохранён. Новый номер не подтверждён, прежние сессии отозваны.")
            else:
                messages.success(request, "Профиль сохранён.")
            return redirect("panel:customer", pk=pk)
    return _render(request, "customer_edit", "Редактирование клиента", "customers", customer=customer, form=form)


@never_cache
@require_POST
@panel_admin_required
@admin_write
def customer_block(request, pk):
    form = BlockCustomerForm(request.POST)
    if form.is_valid():
        try:
            set_block(pk, actor=request.user, reason=form.cleaned_data["reason"], until=form.cleaned_data["until"])
        except CustomerError:
            messages.error(request, "Не удалось заблокировать клиента. Проверьте статус и срок.")
        else:
            messages.success(request, "Клиент заблокирован. Его сессии отозваны.")
    else:
        _action_errors(request, form)
    return redirect("panel:customer", pk=pk)


@never_cache
@require_POST
@panel_admin_required
@admin_write
def customer_unblock(request, pk):
    form = ConfirmationForm(request.POST)
    if form.is_valid():
        try:
            clear_block(pk, actor=request.user)
        except CustomerError:
            messages.error(request, "Не удалось разблокировать клиента.")
        else:
            messages.success(request, "Клиент разблокирован.")
    else:
        _action_errors(request, form)
    return redirect("panel:customer", pk=pk)


@never_cache
@require_safe
@panel_admin_required
def customer_qr(request, pk):
    token = CustomerQRToken.objects.filter(
        customer_id=pk, customer__status=CustomerStatus.ACTIVE, status=QRStatus.ACTIVE,
    ).first()
    if token is None:
        return HttpResponse("Активный QR недоступен.", status=404, content_type="text/plain; charset=utf-8")
    try:
        raw = decrypt_qr(token)
    except CustomerError as exc:
        return HttpResponse("Не удалось показать QR.", status=exc.status_code, content_type="text/plain; charset=utf-8")
    out = BytesIO()
    segno.make_qr(raw).save(out, kind="png", scale=8, dark="#000", light="#fff")
    return HttpResponse(out.getvalue(), content_type="image/png")


@never_cache
@require_POST
@panel_admin_required
@admin_write
def customer_qr_rotate(request, pk):
    form = RotateCustomerForm(request.POST)
    if not form.is_valid():
        _action_errors(request, form)
        return redirect("panel:customer", pk=pk)
    try:
        version = signing.loads(form.cleaned_data["version"], salt=ROTATION_SALT, max_age=3600)
        customer = get_locked_customer(pk)
        current = customer.qr_tokens.filter(status=QRStatus.ACTIVE).values_list("pk", flat=True).first()
        if version != _version(customer, current):
            messages.warning(request, "QR уже изменился. Для повторного перевыпуска подтвердите действие заново.")
        else:
            rotate_qr(customer, actor=request.user)
            messages.success(request, "QR перевыпущен. Для просмотра нажмите «Показать QR».")
    except signing.BadSignature:
        messages.error(request, "Подтверждение устарело. Откройте карточку заново.")
    except CustomerError:
        messages.error(request, "Не удалось перевыпустить QR. Проверьте статус клиента и настройки QR-хранилища.")
    return redirect("panel:customer", pk=pk)


@never_cache
@require_safe
@panel_admin_required
def deletion_requests(request):
    filters = DeletionFilter(request.GET)
    rows = CustomerDeletionRequest.objects.select_related("customer", "resolved_by").only(
        "status", "created_at", "resolved_at", "rejection_reason", "customer__first_name",
        "customer__last_name", "resolved_by__username",
    ).order_by("-created_at", "-pk")
    return _render(request, "customer_deletions", "Запросы на удаление", "customers",
                   filters=filters, page=_page(request, filters.apply(rows)))


@never_cache
@require_POST
@panel_admin_required
@admin_write
def deletion_review(request, customer_id, deletion_id):
    form = ReviewDeletionForm(request.POST)
    if form.is_valid():
        try:
            customer = get_locked_customer(customer_id)
            deletion = get_object_or_404(customer.deletion_requests.all(), pk=deletion_id)
            if deletion.status != RequestStatus.PENDING:
                messages.warning(request, "Запрос уже обработан.")
            else:
                approve = form.cleaned_data["decision"] == "approve"
                review_deletion(customer_id, deletion_id, actor=request.user, approve=approve, reason=form.cleaned_data["reason"])
                messages.success(request, "Удаление одобрено." if approve else "Запрос отклонён.")
        except CustomerError:
            messages.error(request, "Не удалось обработать запрос на удаление.")
    else:
        _action_errors(request, form)
    return redirect("panel:customer_deletions")
