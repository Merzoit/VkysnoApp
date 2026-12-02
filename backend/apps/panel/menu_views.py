from django.contrib import messages
from django.db.models import Count, Prefetch
from django.shortcuts import get_object_or_404, redirect
from django.views.decorators.cache import never_cache
from django.views.decorators.http import require_http_methods, require_safe

from apps.kitchen.models import KitchenStation
from apps.menu.models import MenuCategory, Product

from .access import panel_admin_required
from .management_views import _page, _render, admin_write
from .menu_forms import CategoryFilter, CategoryForm, ProductFilter, ProductForm, STATION_ORDER
from .services.audit import record_action


@never_cache
@require_safe
@panel_admin_required
def categories(request):
    filters = CategoryFilter(request.GET)
    rows = filters.apply(MenuCategory.objects.annotate(product_count=Count("products")))
    return _render(request, "menu_categories", "Категории меню", "menu",
                   filters=filters, page=_page(request, rows), menu_tab="categories")


@never_cache
@require_safe
@panel_admin_required
def products(request):
    filters = ProductFilter(request.GET)
    rows = filters.apply(Product.objects.select_related("category", "kitchen_station")).prefetch_related(
        Prefetch("kitchen_stations", queryset=KitchenStation.objects.order_by(*STATION_ORDER), to_attr="panel_stations"),
    )
    return _render(request, "menu_products", "Блюда", "menu",
                   filters=filters, page=_page(request, rows), menu_tab="products")


@never_cache
@require_http_methods(["GET", "POST"])
@panel_admin_required
@admin_write
def category_form(request, pk=None):
    rows = MenuCategory.objects.all()
    if request.method == "POST":
        rows = rows.select_for_update()
    category = get_object_or_404(rows, pk=pk) if pk else None
    was_active = category.is_active if category else False
    form = CategoryForm(request.POST if request.method == "POST" else None, instance=category)
    if form.is_valid():
        deactivated = was_active and not form.cleaned_data["is_active"]
        if deactivated and request.POST.get("confirm") != "1":
            form.add_error(None, "Подтвердите деактивацию. Блюда этой категории будут скрыты при заказе.")
        else:
            if not pk or form.has_changed():
                saved = form.save(commit=False)
                if pk:
                    saved.version += 1
                saved.save()
                event = "MENU_CATEGORY_CREATED"
                if pk:
                    event = "MENU_CATEGORY_DEACTIVATED" if deactivated else "MENU_CATEGORY_UPDATED"
                record_action(request.user, event, "menu_category", saved, payload={"changed_fields": form.changed_data})
                messages.success(request, "Категория сохранена.")
            return redirect("panel:menu_categories")
    title = f"Категория · {category.name}" if category else "Новая категория"
    return _render(request, "management_form", title, "menu", form=form, back="panel:menu_categories",
                   confirm=bool(pk), confirmation_text="Деактивация категории скроет её блюда при заказе.")


@never_cache
@require_http_methods(["GET", "POST"])
@panel_admin_required
@admin_write
def product_form(request, pk=None):
    rows = Product.objects.all()
    if request.method == "POST":
        rows = rows.select_for_update()
    product = get_object_or_404(rows, pk=pk) if pk else None
    form = ProductForm(request.POST if request.method == "POST" else None, product=product)
    if form.is_valid():
        data = form.cleaned_data
        disabling = product and (
            (product.is_active and not data["is_active"])
            or (product.is_available and not data["is_available"])
        )
        if disabling and request.POST.get("confirm") != "1":
            form.add_error(None, "Подтвердите отключение блюда от продажи.")
        else:
            if _save_product(request.user, product, data):
                messages.success(request, "Блюдо сохранено.")
            return redirect("panel:menu_products")
    title = f"Блюдо · {product.name}" if product else "Новое блюдо"
    return _render(request, "management_form", title, "menu", form=form, back="panel:menu_products",
                   confirm=bool(pk), confirmation_text="Деактивация или стоп-лист скроют блюдо при заказе.")


def _save_product(actor, product, data):
    stations = list(data["kitchen_stations"])
    fields = {name: value for name, value in data.items() if name != "kitchen_stations"}
    if product is None:
        product = Product.objects.create(**fields, kitchen_station=stations[0])
        product.kitchen_stations.set(stations)
        record_action(actor, "MENU_PRODUCT_CREATED", "menu_product", product, payload={
            "price_kopecks": product.price, "stations": [station.code for station in stations],
        })
        return True

    changed = {name for name, value in fields.items() if getattr(product, name) != value}
    old_stations = list(product.kitchen_stations.order_by(*STATION_ORDER))
    old_codes = [station.code for station in old_stations] or [product.kitchen_station.code]
    changed_stations = old_stations != stations or product.kitchen_station_id != stations[0].pk
    if not changed and not changed_stations:
        return False
    original_price = product.price
    for name in changed:
        setattr(product, name, fields[name])
    product.kitchen_station = stations[0]
    product.version += 1
    product.save(update_fields=[*sorted(changed), "kitchen_station", "version", "updated_at"])
    if changed_stations:
        product.kitchen_stations.set(stations)
        record_action(actor, "MENU_PRODUCT_STATIONS_CHANGED", "menu_product", product, payload={
            "old_stations": old_codes,
            "new_stations": [station.code for station in stations],
        })
    if "is_active" in changed:
        event = "MENU_PRODUCT_ACTIVATED" if product.is_active else "MENU_PRODUCT_DEACTIVATED"
        record_action(actor, event, "menu_product", product)
    if "is_available" in changed:
        record_action(actor, "MENU_PRODUCT_AVAILABILITY_CHANGED", "menu_product", product,
                      payload={"is_available": product.is_available})
    edited = changed - {"is_active", "is_available"}
    if edited:
        payload = {"changed_fields": sorted(edited)}
        if "price" in edited:
            payload.update(old_price_kopecks=original_price, new_price_kopecks=product.price)
        record_action(actor, "MENU_PRODUCT_UPDATED", "menu_product", product, payload=payload)
    return True
