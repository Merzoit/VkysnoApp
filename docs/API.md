# API Restaurant POS

**Версия:** 1.2  
**Base URL:** `http://<server-ip>:8000/api/v1/`  
**Стиль:** Django REST Framework  
**Основание:** PROJECT_SPEC.md v2.2  
**MVP:** внутренние заказы; без import API

---

## 1. Общие соглашения

### Формат

JSON; UUID; деньги — целые копейки (`int`); даты — ISO-8601 UTC.

### Два независимых механизма auth

| Механизм | Назначение |
|----------|------------|
| **User JWT** | Пользователь (ADMIN / OPERATOR / …): login → access + refresh |
| **Device Token** | Зарегистрированное устройство после pairing |

Типичные заголовки после настройки планшета:

```http
Authorization: Bearer <user_access_jwt>   # когда нужен пользовательский контекст
X-Device-Id: <device_uuid>
X-Device-Token: <device_token>
```

Кухонные операции могут опираться на Device Token + роль устройства; мутации заказов/меню/оплаты требуют User JWT с нужной ролью **и** активного устройства.

Ошибки: `{ "error": { "code", "message", "details" } }`.  
Идемпотентность: `Idempotency-Key` / `operation_id`.

---

## 2. Auth (User JWT)

| Method | Path | Доступ | Описание |
|--------|------|--------|----------|
| POST | `/auth/login/` | public | → access, refresh, user |
| POST | `/auth/refresh/` | public | |
| POST | `/auth/logout/` | user JWT | |

---

## 3. Devices и pairing

Самостоятельная регистрация без разрешения администратора **запрещена**.

### 3.1. Процесс первоначальной привязки

1. ADMIN (User JWT) создаёт одноразовый pairing code с типом устройства и (для кухни) station.  
2. Оператор/техник вводит код на планшете.  
3. Планшет вызывает `POST /devices/pair/` с кодом и данными устройства (**без** Device Token).  
4. Сервер проверяет код (hash, expiry, not used, not revoked), создаёт `devices`, выдаёт **Device Token один раз**.  
5. Код помечается использованным.  
6. ADMIN может отозвать Device Token (`revoke`).

### 3.2. Endpoints

| Method | Path | Доступ | Описание |
|--------|------|--------|----------|
| POST | `/devices/pairing-codes/` | ADMIN | Создать код |
| GET | `/devices/` | ADMIN, OPERATOR | Список |
| GET | `/devices/{id}/` | ADMIN, OPERATOR | Детали |
| PATCH | `/devices/{id}/` | ADMIN | Имя, active, station |
| POST | `/devices/pair/` | public + valid code | Регистрация + выдача token |
| POST | `/devices/{id}/revoke/` | ADMIN | Отзыв Device Token / deactivate |
| POST | `/devices/heartbeat/` | device token | last_seen, app_version |

**Create pairing code (ADMIN):**

```json
{
  "device_type": "KITCHEN",
  "kitchen_station_code": "HOT",
  "name_hint": "Hot tablet 1",
  "ttl_minutes": 30
}
```

Ответ (код показать один раз):

```json
{
  "id": "...",
  "code": "AB12-CD34",
  "expires_at": "..."
}
```

**Pair (планшет):**

```json
{
  "code": "AB12-CD34",
  "device_id": "uuid-from-client",
  "name": "Kitchen Hot 1",
  "app_version": "1.0.0",
  "meta": {}
}
```

Ответ:

```json
{
  "device": { "id": "...", "device_type": "KITCHEN", "kitchen_station_code": "HOT", "role": "KITCHEN" },
  "device_token": "<show-once>"
}
```

Правила: KITCHEN без station → 400; повторный pair с тем же использованным кодом → 400; отозванный token → 401 на защищённых API.

---

## 4. Menu (foundation — read-only API)

Доступ: User JWT **или** валидный Device Token (`X-Device-Id` + `X-Device-Token`).  
Управление каталогом на этом этапе — через Django Admin. Write REST (POST/PATCH) — на следующих этапах.

| Method | Path | Описание |
|--------|------|----------|
| GET | `/menu/` | Снимок: активные категории + вложенные активные и доступные блюда |
| GET | `/menu/categories/` | Список активных категорий (по `sort_order`) |
| GET | `/menu/products/` | Активные и доступные блюда; `?category=<uuid>` |
| GET | `/menu/stations/` | Активные кухонные направления |

### Правила видимости в GET-меню

- Категория: только `is_active=true`.
- Блюдо: только `is_active=true` **и** `is_available=true` **и** категория активна (`category.is_active=true`).
- Сортировка: `sort_order`, затем `name`.
- `price` — целое число в **минимальных денежных единицах** (копейки), не float.
- `GET /menu/products/?category=<uuid>` для неактивной категории возвращает пустой список.

### Пример `GET /api/v1/menu/`

```json
{
  "categories": [
    {
      "id": "…",
      "name": "Супы",
      "description": "",
      "image_url": "",
      "sort_order": 1,
      "is_active": true,
      "version": 1,
      "updated_at": "2026-11-30T12:00:00Z",
      "products": [
        {
          "id": "…",
          "category_id": "…",
          "name": "Борщ",
          "description": "",
          "price": 35000,
          "image_url": "",
          "kitchen_station_code": "HOT",
          "prep_time_minutes": 15,
          "sort_order": 1,
          "is_active": true,
          "is_available": true,
          "version": 1,
          "updated_at": "2026-11-30T12:00:00Z"
        }
      ]
    }
  ]
}
```

Позже: write API оператора, `since_version`, события `MENU_*`, отдельная таблица стоп-листа.

---

## 5. Promotions

CRUD для OPERATOR. Kitchen → 403. Изменения не ретроактивны.

---

## 6. Customers & Loyalty

Регистрация, поиск POS, клиентские сессии, QR и офлайн-синхронизация описаны
в [API клиентского ядра](CUSTOMERS.md).

Запланированные маршруты лояльности:

| Method | Path | Примечание |
|--------|------|------------|
| GET | `/customers/{id}/loyalty/` | Баланс |
| POST | `/customers/{id}/loyalty/redeem/` | Только online, серверная транзакция |
| POST | `/customers/{id}/loyalty/adjust/` | ADMIN/OPERATOR с указанием причины |

Accrual — следствие `ORDER_COMPLETED` на сервере, не отдельная «кнопка начислить» в обход сервиса.

Offline redeem → клиент **не** ставит заказ с бонусами; API redeem без сервера недоступен (см. SYNC.md).

---

## 7. Orders (внутренние, foundation)

**Auth:** User JWT (`OPERATOR`|`ADMIN`) **и** активный Device Token на всех endpoints ниже.  
`KITCHEN` → 403.

| Method | Path | Описание |
|--------|------|----------|
| GET | `/orders/` | Список (новые сверху) |
| POST | `/orders/` | Создание INTERNAL_OPERATOR |
| GET | `/orders/{id}/` | Детали + items + events |
| POST | `/orders/{id}/cancel/` | Отмена (не refund) |
| POST | `/orders/{id}/confirm-payment/` | Ручное подтверждение оплаты |

Позже: `items/` add/cancel, `complete/` + accrual, kitchen endpoints.

`source` выставляет сервер: `INTERNAL_OPERATOR`. Клиент не задаёт source / payment_status / actor / audit fields.

### 7.1. Create

```json
{
  "operation_id": "uuid",
  "id": "order-uuid",
  "customer_id": null,
  "comment": "",
  "client_created_at": "2026-11-30T12:00:00Z",
  "menu_version": 3,
  "bonus_to_spend": 0,
  "promotion_ids": [],
  "items": [
    {
      "id": "item-uuid",
      "product_id": "uuid",
      "quantity": 2,
      "comment": "",
      "client_snapshot": {
        "product_name": "Борщ",
        "unit_price": 35000,
        "discount": 0,
        "kitchen_station_code": "HOT",
        "menu_version": 3
      }
    }
  ]
}
```

Деньги — **копейки (int)**. Client snapshot сравнивается с каталогом; суммы считает только сервер (`PricingService` из `Product.price`).

Сервер:

1. Строгая идемпотентность: unique `id` + `create_operation_id` + hash нормализованного payload. Identical replay → существующий заказ; другой payload → `409 IDEMPOTENCY_CONFLICT`.  
2. `bonus_to_spend > 0` → `400 BONUS_REDEEM_REQUIRED` (loyalty ещё не на этом этапе).  
3. Snapshot mismatch (name/price/discount/station) → `409 PRICE_CONFLICT`.  
4. `menu_version` должна **точно** совпадать с каталогом: order-level = `max(Product.version)` по позициям; item snapshot = `Product.version`. Меньше или больше → `409 MENU_VERSION_STALE`.  
5. Product/category читаются под `SELECT FOR UPDATE` (stable UUID order) в транзакции create.  
6. `Order.number` — PostgreSQL sequence (`orders_order_number_seq`), не `MAX+1`.  
7. Persist immutable item snapshots + `ORDER_CREATED`; `payment_status=UNPAID`.

### 7.2. Confirm payment (OPERATOR)

```json
{
  "operation_id": "uuid",
  "payment_method": "CASH_EXTERNAL",
  "payment_reference": "optional",
  "paid_at": "2026-11-30T12:05:00Z"
}
```

Сервер:

- JWT OPERATOR/ADMIN + active device.  
- Unique `payment_operation_id` + `payment_request_hash` (operation_id, method, reference, paid_at).  
- Replay того же op с тем же непустым hash → существующий результат без дублей event/audit.  
- Replay того же op с другим payload **или** с пустым stored hash (legacy) → `409 IDEMPOTENCY_CONFLICT` без изменения payment fields/events/audit.  
- Уже `PAID` с другим op → 200 с исходными payment fields, без новых event/AuditLog.  
- Атомарно: `payment_status=PAID`, audit fields, `AuditLog`, `PAYMENT_CONFIRMED`.

### 7.3. Cancel

`cooking_status=CANCELLED`, items cancelled, event `ORDER_CANCELLED`.  
**Не** меняет `payment_status` (cancel ≠ refund).

### 7.4. Order DTO

`source`, cooking/payment status, суммы (копейки), items со snapshots, payment audit fields, events.

---

## 8. Источники заказов

**В API MVP нет** `POST /order-sources/import/` и нет DTO импорта.

Источник — поле заказа, выставляемое ядром.  
Будущий import API проектируется вместе с реальной интеграцией.

---

## 9. Kitchen (foundation)

**Auth:** JWT роль **только** `KITCHEN` + Device Token активного kitchen-устройства с назначенной `KitchenStation`.  
OPERATOR/ADMIN → 403. Станция берётся только из `request.device`, не из query/body.

| Method | Path | Описание |
|--------|------|----------|
| GET | `/kitchen/orders/` | Позиции своей станции (`?status=` optional) |
| GET | `/kitchen/items/{id}/` | Детали своей позиции (чужая → 404) |
| POST | `/kitchen/items/{id}/status/` | Смена статуса позиции |

По умолчанию список без `READY`/`CANCELLED`. Сортировка: старые сначала.

### Item status machine

```text
NEW → PREPARING | CANCELLED
PREPARING → READY | CANCELLED
READY / CANCELLED — terminal
```

`POST .../status/` body: `{ "status", "operation_id" }`.  
Идемпотентность через `KitchenStatusIdempotencyReceipt` (`operation_id` unique + `request_hash`):  
включая no-op, когда статус уже целевой (receipt без нового `ITEM_STATUS_CHANGED`).  
Reuse `operation_id` с другим `item_id`/`status` → `409 IDEMPOTENCY_CONFLICT`. Чужая станция → 404.

### Order cooking_status aggregate

| Items | Order.cooking_status |
|-------|----------------------|
| все NEW | NEW |
| есть PREPARING | IN_PROGRESS |
| все READY/CANCELLED и ≥1 READY | READY |
| все CANCELLED | CANCELLED |

`payment_status` и суммы не меняются.

---

## 10. Sync

| Method | Path |
|--------|------|
| POST | `/sync/push/` |
| GET | `/sync/pull/?after_seq=` |
| POST | `/sync/ack/` |

Требуют Device Token (+ User JWT для пользовательских операций в payload, где применимо).  
Контракт — `SYNC.md`.

---

## 11. WebSocket (kitchen foundation)

**URL:** `ws://<server-ip>:8000/ws/v1/kitchen/`

**Auth (handshake headers only):**
```http
Origin: http://<server-host>
X-Device-Id: <device_uuid>
X-Device-Token: <device_token>
```
Токены в query string **запрещены**. Origin проверяется (`AllowedHostsOriginValidator` / `DJANGO_ALLOWED_HOSTS`).

Только **KITCHEN** device с активным token и назначенной `KitchenStation`. Подписка только на `kitchen_station_{station_id}` своей станции.

**После connect:** сервер шлёт `connection.ready`; клиент обязан сделать REST `GET /api/v1/kitchen/orders/` для восстановления состояния. WebSocket = уведомления; REST = источник истины (best-effort delivery, без replay).

**Клиент → сервер:** только `{"type":"ping"}` → `{"type":"pong"}`. Смена статусов через WS запрещена.

**Сервер → клиент:**
- `kitchen.items.created` — позиции заказа для этой станции
- `kitchen.item.status_changed` — факт смены статуса (не no-op)

События публикуются через `transaction.on_commit`; сбой Redis не откатывает REST-операции.

*Клиенты без custom headers (некоторые mobile WS stacks): планируется краткоживущий one-time WebSocket ticket — не реализуется в этом этапе; не использовать URL-токены.*

---

## 11b. WebSocket (sync — позже)

`ws://<server>/ws/sync/` с device auth.  

Catch-up через pull обязателен после reconnect.

---

## 12. Матрица доступа (MVP)

| Ресурс | ADMIN | OPERATOR | KITCHEN |
|--------|-------|----------|---------|
| Pairing codes | ✓ | ✗ | ✗ |
| Pair device | — (public+code) | — | — |
| Revoke device | ✓ | ✗ | ✗ |
| Menu write | ✓ | ✓ | ✗ |
| Orders / payment confirm | ✓ | ✓ | ✗ |
| Loyalty redeem | ✓ | ✓ | ✗ |
| Kitchen status | ✗ | read via orders | ✓ |
| Sync | ✓ | ✓ | ✓ |
| Import external | — | — | — |

---

## 13. Версионирование

Префикс `/api/v1/`. Breaking → `/api/v2/`.
