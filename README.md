# Restaurant POS (VkysnoApp)

Локальная **offline-first** система автоматизации ресторана для Android-планшетов.

## Стек

| Слой | Технологии |
|------|------------|
| Backend | Python 3.12, Django, DRF, Django Channels |
| DB / broker | PostgreSQL 16, Redis 7 |
| Android | Kotlin, Jetpack Compose, Hilt, Room, DataStore |
| Deploy | Docker Compose на Mini PC / LAN |

## Текущий статус

**Android Foundation (этап 5.1):** проект в `android/` — настройка сервера, pairing, Keystore Device Token, heartbeat, Room skeleton.  
Ранее: Kitchen realtime/API, Orders, menu, этап 0–1 + hardening.

Спецификация: `PROJECT_SPEC.md` **v2.2**

## Быстрый старт Backend

```bash
# 1. Переменные окружения
cp .env.example .env

# 2. Сборка и запуск
docker compose up --build -d

# 3. Проверка
curl http://localhost:8000/api/health/

# 4. Суперпользователь (роль ADMIN подставится автоматически)
docker compose exec web python manage.py createsuperuser

# 5. Тесты
docker compose exec web pytest
```

Сервисы: `web` (ASGI/uvicorn) · `db` (Postgres) · `redis` (Channels).

Данные Postgres и Redis сохраняются в Docker volumes.

**Сеть:** Postgres и Redis публикуются только на `127.0.0.1` (недоступны планшетам в LAN).  
API (`web`) слушает `0.0.0.0:8000` — доступен планшетам. Внутри Compose сервисы ходят друг к другу по именам `db` / `redis`.

**Pairing:** `POST /api/v1/devices/pair/` ограничен throttle (`THROTTLE_DEVICE_PAIR`, `THROTTLE_DEVICE_PAIR_BURST` в `.env`).

### Полезные URL

| URL | Описание |
|-----|----------|
| `GET /api/health/` | БД + Redis |
| `POST /api/v1/auth/login/` | JWT |
| `POST /api/v1/devices/pairing-codes/` | ADMIN — код привязки |
| `POST /api/v1/devices/pair/` | Регистрация планшета |
| `GET /api/v1/menu/` | Меню (категории + блюда) |
| `GET /api/v1/menu/categories/` | Активные категории |
| `GET /api/v1/menu/products/` | Доступные блюда (`?category=`) |
| `GET /api/v1/menu/stations/` | Кухонные направления |
| `GET/POST /api/v1/orders/` | Список / создание заказа (OPERATOR+device) |
| `GET /api/v1/orders/{id}/` | Детали заказа |
| `POST /api/v1/orders/{id}/cancel/` | Отмена (не refund) |
| `POST /api/v1/orders/{id}/confirm-payment/` | Подтверждение оплаты |
| `GET /api/v1/kitchen/orders/` | Позиции станции устройства (KITCHEN) |
| `GET /api/v1/kitchen/items/{id}/` | Детали позиции |
| `POST /api/v1/kitchen/items/{id}/status/` | Смена статуса позиции |
| `WS /ws/v1/kitchen/` | Уведомления кухни (Device headers + Origin) |
| `/admin/` | Django admin (меню, заказы, audit) |

Цены и суммы заказов в API — **целые копейки** (например `35000` = 350.00 ₽).

## MVP

### Панель на серверном ПК

После `docker compose up --build -d` откройте [панель Vkysno](http://localhost:8001/)
в браузере на серверном ПК и войдите под учётной записью с ролью ADMIN.
Compose публикует панель только на `127.0.0.1:8001`. Android API продолжает
работать на порту 8000 (или порту из `WEB_PORT`).

Главная показывает проверки Django, PostgreSQL и Redis, количество устройств
и последние записи аудита. Планшет считается на связи, если его регистрация
действует и последняя активность была не более 30 минут назад. Интервал выбран
с запасом относительно 15-минутного периода heartbeat Android.

В разделе «Устройства» можно отключать планшеты, отзывать токены и создавать
коды подключения. Код отображается только сразу после создания. Чтобы повторно
подключить планшет с отозванным токеном, сбросьте на нём регистрацию и используйте
новый код. В разделе «Сотрудники» можно создавать и редактировать учётные записи,
блокировать вход и назначать новый пароль. Панель сохраняет эти действия в журнал
аудита и защищает последнего активного администратора от блокировки и понижения
роли. В разделе «Меню» можно редактировать категории и блюда, задавать порядок
показа, менять цены и стоп-лист, назначать одну или несколько кухонных станций.
Изменения меню применяются к новым заказам. Раздел «Заказы» позволяет найти
заказ по номеру или UUID и просмотреть его позиции, подтверждение оплаты,
задачи каждой кухонной станции и сохранённые события. Карточка доступна только
для чтения. В разделе «Клиенты» доступны профили, согласия, история покупок,
показ и перевыпуск QR, блокировка и рассмотрение запросов на удаление.
Остальные разделы находятся в разработке.

Проверка с серверного ПК

```bash
docker compose config --quiet
docker compose ps
curl -fL http://127.0.0.1:8001/
curl -f http://127.0.0.1:8000/api/health/
docker compose exec panel python manage.py check
docker compose exec web pytest
```

**Планшеты:** OPERATOR · HOT · COLD · GRILL (четыре отдельных устройства).  
**Заказы:** только `INTERNAL_OPERATOR`.  
**Не в MVP:** EXTERNAL_DATABASE, Kiosk.

## Документация

| Файл | Содержание |
|------|------------|
| [PROJECT_SPEC.md](PROJECT_SPEC.md) | ТЗ |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Архитектура |
| [docs/DATABASE.md](docs/DATABASE.md) | Схема БД |
| [docs/API.md](docs/API.md) | API |
| [docs/SYNC.md](docs/SYNC.md) | Offline-first |
| [docs/ORDER_PROCESSING.md](docs/ORDER_PROCESSING.md) | Заказы |
| [docs/SECURITY.md](docs/SECURITY.md) | Безопасность |
| [docs/DEVELOPMENT_PLAN.md](docs/DEVELOPMENT_PLAN.md) | План |

## Структура репозитория

```text
VkysnoApp/
├── PROJECT_SPEC.md
├── README.md
├── docker-compose.yml
├── .env.example
├── backend/
│   ├── config/          # Django settings, ASGI
│   ├── apps/
│   │   ├── core/
│   │   ├── accounts/
│   │   ├── devices/
│   │   ├── kitchen/     # станции HOT/COLD/GRILL
│   │   ├── menu/        # каркас
│   │   ├── orders/      # Orders foundation
│   │   ├── payments/    # каркас
│   │   ├── loyalty/     # каркас
│   │   └── sync/        # каркас
│   ├── manage.py
│   ├── Dockerfile
│   └── requirements.txt
├── docs/
└── android/             # Android Foundation (pairing, health, heartbeat)
```

Android: см. [android/README.md](android/README.md).

## Принципы

1. Offline-first (без offline-списания бонусов).  
2. Единый OrderProcessingService (следующие этапы).  
3. Pairing + User JWT / Device Token.  
4. Секреты только в `.env` (не в Git).

## Репозиторий

https://github.com/Merzoit/VkysnoApp
