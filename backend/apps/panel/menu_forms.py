from decimal import Decimal

from django import forms
from django.db.models import Q

from apps.kitchen.models import KitchenStation
from apps.menu.models import MenuCategory, Product

from .management_forms import ACTIVITY

MAX_INTEGER = 2_147_483_647
STATION_ORDER = ("sort_order", "code")
SORT_CHOICES = (
    ("", "По порядку отображения"), ("name", "По названию"), ("-name", "По названию (Я–А)"),
)


class CategoryFilter(forms.Form):
    q = forms.CharField(label="Название", max_length=128, required=False)
    activity = forms.ChoiceField(label="Активность", choices=ACTIVITY, required=False)
    sort = forms.ChoiceField(label="Сортировка", choices=SORT_CHOICES, required=False)

    def apply(self, queryset):
        if not self.is_valid():
            return queryset.order_by("sort_order", "name", "pk")
        if self.cleaned_data["q"]:
            queryset = queryset.filter(name__icontains=self.cleaned_data["q"])
        if self.cleaned_data["activity"]:
            queryset = queryset.filter(is_active=self.cleaned_data["activity"] == "active")
        sort = self.cleaned_data["sort"]
        return queryset.order_by(sort, "pk") if sort else queryset.order_by("sort_order", "name", "pk")


class ProductFilter(CategoryFilter):
    category = forms.ModelChoiceField(
        label="Категория", queryset=MenuCategory.objects.all(), empty_label="Все", required=False,
    )
    station = forms.ModelChoiceField(
        label="Станция", queryset=KitchenStation.objects.order_by(*STATION_ORDER), empty_label="Все",
        required=False,
    )
    availability = forms.ChoiceField(
        label="Доступность", choices=(("", "Все"), ("yes", "Доступно"), ("no", "Недоступно")),
        required=False,
    )
    sort = forms.ChoiceField(
        label="Сортировка", choices=(*SORT_CHOICES, ("price", "Сначала дешевле"), ("-price", "Сначала дороже")),
        required=False,
    )

    def apply(self, queryset):
        queryset = super().apply(queryset)
        if not self.is_valid():
            return queryset
        if self.cleaned_data["category"]:
            queryset = queryset.filter(category=self.cleaned_data["category"])
        if self.cleaned_data["station"]:
            station = self.cleaned_data["station"]
            queryset = queryset.filter(
                Q(kitchen_stations=station) | Q(kitchen_stations__isnull=True, kitchen_station=station),
            ).distinct()
        if self.cleaned_data["availability"]:
            queryset = queryset.filter(is_available=self.cleaned_data["availability"] == "yes")
        return queryset


class CategoryForm(forms.ModelForm):
    class Meta:
        model = MenuCategory
        fields = ("name", "description", "image_url", "sort_order", "is_active")
        labels = {
            "name": "Название", "description": "Описание", "image_url": "Ссылка на фото",
            "sort_order": "Порядок отображения", "is_active": "Активна",
        }


class ProductForm(forms.Form):
    # Product.clean() validates persisted M2M rows. Validate the submitted set here
    # so an administrator can also replace stations that have since been disabled.
    name = forms.CharField(label="Название", max_length=128)
    description = forms.CharField(label="Описание", widget=forms.Textarea, required=False)
    category = forms.ModelChoiceField(label="Категория", queryset=MenuCategory.objects.all())
    price = forms.DecimalField(
        label="Цена, ₽", min_value=Decimal("0"), max_value=Decimal(MAX_INTEGER) / 100,
        max_digits=10, decimal_places=2, localize=True,
    )
    image_url = forms.URLField(label="Ссылка на фото", max_length=512, required=False)
    prep_time_minutes = forms.IntegerField(
        label="Время приготовления, мин", required=False, min_value=0, max_value=MAX_INTEGER,
    )
    sort_order = forms.IntegerField(label="Порядок отображения", min_value=0, max_value=MAX_INTEGER, initial=0)
    is_active = forms.BooleanField(label="Активно", required=False, initial=True)
    is_available = forms.BooleanField(label="Доступно для заказа", required=False, initial=True)
    kitchen_stations = forms.ModelMultipleChoiceField(
        label="Кухонные станции", queryset=KitchenStation.objects.filter(is_active=True).order_by(*STATION_ORDER),
        widget=forms.CheckboxSelectMultiple,
    )

    def __init__(self, *args, product: Product | None = None, **kwargs):
        super().__init__(*args, **kwargs)
        if product is not None:
            self.initial.update({name: getattr(product, name) for name in self.fields if name != "kitchen_stations"})
            self.initial["price"] = Decimal(product.price).scaleb(-2)
            self.initial["kitchen_stations"] = [station.pk for station in product.ordered_kitchen_stations()]

    def clean_price(self):
        return int(self.cleaned_data["price"] * 100)
