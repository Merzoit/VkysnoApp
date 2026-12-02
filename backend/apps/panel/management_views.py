from functools import wraps
from uuid import uuid4

from django.contrib import messages
from django.contrib.auth import update_session_auth_hash
from django.core.exceptions import PermissionDenied
from django.core.paginator import Paginator
from django.db import IntegrityError, transaction
from django.db.models import BooleanField, ExpressionWrapper
from django.http import Http404
from django.shortcuts import get_object_or_404, redirect, render
from django.views.decorators.cache import never_cache
from django.views.decorators.http import require_http_methods, require_POST, require_safe

from apps.accounts.models import Role, RoleCode, User
from apps.core.models import AuditLog
from apps.devices.models import Device, DevicePairingCode
from apps.devices.services.pairing import PairingCodeCreateError, create_pairing_code

from .access import panel_admin_required
from .constants import PENDING_SECTIONS
from .management_forms import (
    DeviceFilter, EmployeeCreateForm, EmployeeEditForm, EmployeeFilter,
    EmployeePasswordForm, PairingForm,
)
from .services.audit import record_action
from .services.device_stats import device_online_condition


def _render(request, template, title, section, **context):
    return render(request, f"panel/{template}.html", {
        "title": title, "section": section, "pending_sections": PENDING_SECTIONS, **context,
    })


def _page(request, queryset):
    return Paginator(queryset, 25).get_page(request.GET.get("page"))


def admin_write(view):
    @wraps(view)
    def wrapped(request, *args, **kwargs):
        if request.method != "POST":
            return view(request, *args, **kwargs)
        with transaction.atomic():
            # Serialize panel mutations before locking a target or counting active admins.
            Role.objects.select_for_update(no_key=True).get(code=RoleCode.ADMIN)
            actor = User.objects.filter(
                pk=request.user.pk, is_active=True, role__code=RoleCode.ADMIN,
            ).first()
            if actor is None:
                raise PermissionDenied
            request.user = actor
            return view(request, *args, **kwargs)
    return wrapped


def _devices():
    return Device.objects.select_related("role", "kitchen_station").defer(
        "auth_token_hash", "meta", "role__permissions",
    ).annotate(online=ExpressionWrapper(device_online_condition(), output_field=BooleanField()))


@never_cache
@require_safe
@panel_admin_required
def devices(request):
    filters = DeviceFilter(request.GET)
    rows = filters.apply(_devices()).order_by("name", "pk")
    return _render(request, "devices", "Устройства", "devices", page=_page(request, rows), filters=filters)


@never_cache
@require_safe
@panel_admin_required
def device_detail(request, pk):
    device = get_object_or_404(_devices(), pk=pk)
    events = AuditLog.objects.filter(device_id=pk).values("action", "created_at")[:10]
    return _render(request, "device", device.name, "devices", device=device, events=events)


@never_cache
@require_POST
@panel_admin_required
@admin_write
def device_action(request, pk, action):
    device = get_object_or_404(Device.objects.select_for_update(), pk=pk)
    if action == "reactivate":
        if device.token_revoked_at is not None or not device.auth_token_hash:
            messages.error(request, "Нужна новая регистрация устройства по коду подключения.")
            return redirect("panel:device", pk=pk)
        if device.is_active:
            return redirect("panel:device", pk=pk)
        device.is_active = True
        device.save(update_fields=["is_active"])
        event = "DEVICE_REACTIVATED"
    elif action in {"deactivate", "revoke"}:
        if device.token_revoked_at is not None:
            return redirect("panel:device", pk=pk)
        device.revoke_token()
        event = "DEVICE_DEACTIVATED" if action == "deactivate" else "DEVICE_TOKEN_REVOKED"
    else:
        raise Http404
    record_action(request.user, event, "device", device, device=device)
    messages.success(request, "Состояние устройства обновлено.")
    return redirect("panel:device", pk=pk)


@never_cache
@require_safe
@panel_admin_required
def pairing_codes(request):
    codes = DevicePairingCode.objects.select_related(
        "kitchen_station", "created_by", "used_by_device",
    ).only(
        "device_type", "kitchen_station__code", "created_by__username", "used_by_device__name",
        "created_at", "expires_at", "used_at", "is_revoked",
    ).order_by("-created_at", "pk")
    return _render(request, "pairing_codes", "Коды подключения", "devices", page=_page(request, codes))


@never_cache
@require_http_methods(["GET", "POST"])
@panel_admin_required
@admin_write
def pairing_create(request):
    form = PairingForm(request.POST if request.method == "POST" else None, initial={"request_id": uuid4()})
    if form.is_valid():
        data = form.cleaned_data
        request_id = str(data["request_id"])
        if AuditLog.objects.filter(
            actor_user=request.user, action="PAIRING_CODE_CREATED", payload__request_id=request_id,
        ).exists():
            messages.info(request, "Этот запрос уже обработан.")
            return redirect("panel:pairing_codes")
        try:
            result = create_pairing_code(
                created_by=request.user, device_type=data["device_type"],
                ttl_minutes=data["ttl_minutes"], name_hint=data["name_hint"],
                kitchen_station=data["kitchen_station"],
            )
        except (PairingCodeCreateError, Role.DoesNotExist):
            form.add_error(None, "Не удалось создать код. Проверьте тип устройства и станцию.")
        else:
            record_action(request.user, "PAIRING_CODE_CREATED", "pairing_code", result.pairing, payload={
                "request_id": request_id, "device_type": data["device_type"],
            })
            return _render(request, "pairing_created", "Код подключения создан", "devices",
                           code=result.raw_code, expires_at=result.pairing.expires_at)
    return _render(request, "management_form", "Создать код подключения", "devices",
                   form=form, back="panel:pairing_codes")


@never_cache
@require_POST
@panel_admin_required
@admin_write
def pairing_revoke(request, pk):
    pairing = get_object_or_404(DevicePairingCode.objects.select_for_update().defer("code_hash"), pk=pk)
    if pairing.is_usable:
        pairing.is_revoked = True
        pairing.save(update_fields=["is_revoked"])
        record_action(request.user, "PAIRING_CODE_REVOKED", "pairing_code", pairing)
        messages.success(request, "Код подключения отозван.")
    else:
        messages.info(request, "Код уже недействителен.")
    return redirect("panel:pairing_codes")


def _employee_manageable(actor, employee):
    # A panel role must not let its holder take over a privileged Django account.
    return (
        actor.pk == employee.pk or actor.is_superuser
        or not (employee.is_staff or employee.is_superuser)
    )


@never_cache
@require_safe
@panel_admin_required
def employees(request):
    filters = EmployeeFilter(request.GET)
    rows = filters.apply(User.objects.select_related("role").defer("password", "role__permissions"))
    page = _page(request, rows.order_by("username", "pk"))
    for employee in page:
        employee.manageable = _employee_manageable(request.user, employee)
    return _render(request, "employees", "Сотрудники", "employees", page=page, filters=filters)


@never_cache
@require_http_methods(["GET", "POST"])
@panel_admin_required
@admin_write
def employee_create(request):
    form = EmployeeCreateForm(request.POST if request.method == "POST" else None)
    if form.is_valid():
        try:
            with transaction.atomic():
                employee = form.save()
        except IntegrityError:
            if not User.objects.filter(username=form.cleaned_data["username"]).exists():
                raise
            form.add_error("username", "Сотрудник с таким логином уже существует.")
        else:
            record_action(request.user, "EMPLOYEE_CREATED", "employee", employee)
            messages.success(request, "Сотрудник создан.")
            return redirect("panel:employees")
    return _render(request, "management_form", "Добавить сотрудника", "employees",
                   form=form, back="panel:employees")


def _employee_target(request, pk):
    rows = User.objects.all()
    if request.method == "POST":
        rows = rows.select_for_update()
    employee = get_object_or_404(rows, pk=pk)
    if not _employee_manageable(request.user, employee):
        raise PermissionDenied
    return employee


@never_cache
@require_http_methods(["GET", "POST"])
@panel_admin_required
@admin_write
def employee_edit(request, pk):
    employee = _employee_target(request, pk)
    was_active = employee.is_active
    was_active_admin = was_active and employee.role_code == RoleCode.ADMIN
    form = EmployeeEditForm(request.POST if request.method == "POST" else None, instance=employee)
    if form.is_valid():
        is_active_admin = employee.is_active and employee.role_code == RoleCode.ADMIN
        if was_active_admin and not is_active_admin and not User.objects.filter(
            is_active=True, role__code=RoleCode.ADMIN,
        ).exclude(pk=pk).exists():
            form.add_error(None, "В системе должен остаться хотя бы один активный администратор.")
        else:
            if form.has_changed():
                employee = form.save()
                event = "EMPLOYEE_UPDATED"
                if was_active != employee.is_active:
                    event = "EMPLOYEE_REACTIVATED" if employee.is_active else "EMPLOYEE_DEACTIVATED"
                record_action(request.user, event, "employee", employee, payload={
                    "changed_fields": form.changed_data,
                })
                messages.success(request, "Изменения сотрудника сохранены.")
            if request.user.pk == pk and not is_active_admin:
                return redirect("panel:login")
            return redirect("panel:employees")
    return _render(request, "management_form", f"Сотрудник · {employee.username}", "employees",
                   form=form, back="panel:employees", confirm=True)


@never_cache
@require_http_methods(["GET", "POST"])
@panel_admin_required
@admin_write
def employee_password(request, pk):
    employee = _employee_target(request, pk)
    form = EmployeePasswordForm(employee, request.POST if request.method == "POST" else None)
    if form.is_valid():
        employee = form.save()
        record_action(request.user, "EMPLOYEE_PASSWORD_CHANGED", "employee", employee)
        if request.user.pk == pk:
            update_session_auth_hash(request, employee)
        messages.success(request, "Пароль изменён.")
        return redirect("panel:employees")
    return _render(request, "management_form", f"Пароль · {employee.username}", "employees",
                   form=form, back="panel:employees", confirm=True)
