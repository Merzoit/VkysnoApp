# API Restaurant POS

**Версия:** 1.0  
**Base URL:** `http://<server-ip>:8000/api/v1/`  
**Стиль:** Django REST Framework  
**Основание:** PROJECT_SPEC.md §12, §14

---

## 1. Общие соглашения

### 1.1. Формат

- JSON (`Content-Type: application/json`)
- UUID в path и теле — строка RFC 4122
- Деньги — строки decimal (`"12.50"`) или числа с фиксированной точностью; клиент обязан не использовать binary float для расчётов
- Даты — ISO-8601 UTC (`2026-11-30T13:05:00Z`)

### 1.2. Авторизация

```http
Authorization: Bearer <access_token>
X-Device-Id: <device_uuid>
```

- User JWT: login/refresh.
- Device должен быть зарегистрирован и `is_active=true`.
- Для части device-only операций допускается device token (уточняется на этапе реализации auth), но RBAC всегда серверный.

### 1.3. Ошибки

```json
{
  "error": {
    "code": "VALIDATION_ERROR",
    "message": "Human readable",
    "details": {}
  }
}
```

Частые коды: `UNAUTHORIZED`, `FORBIDDEN`, `NOT_FOUND`, `CONFLICT`, `DUPLICATE_OPERATION`, `PAYMENT_NOT_CONFIRMED`, `STATION_MISMATCH`, `IDEMPOTENCY_CONFLICT`.

### 1.4. Идемпотентность мутаций

Клиент передаёт:

```http
Idempotency-Key: <operation_uuid>
```

или поле `operation_id` в теле sync/orders.  
Повтор с тем же ключом → тот же результат, без повторного side-effect.

### 1.5. Пагинация / фильтры

```text
?page=1&page_size=50
?updated_since=<iso>
?status=NEW
```

Ответы списков:

```json
{
  "count": 100,
  "next": "...",
  "previous": null,
  "results": []
}
```

---

## 2. Auth

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| POST | `/auth/login/` | public | username/password → access + refresh |
| POST | `/auth/refresh/` | public | refresh → access |
| POST | `/auth/logout/` | auth | инвалидация refresh (blacklist/rotation) |

**Login response (эскиз):**

```json
{
  "access": "...",
  "refresh": "...",
  "user": {
    "id": "...",
    "username": "operator1",
    "role": "OPERATOR"
  }
}
```

---

## 3. Devices

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| POST | `/devices/register/` | auth (bootstrap) | Регистрация планшета |
| GET | `/devices/` | OPERATOR/ADMIN | Список устройств |
| GET | `/devices/{id}/` | OPERATOR/ADMIN | Детали |
| PATCH | `/devices/{id}/` | ADMIN | Активация, переименование, station |
| POST | `/devices/heartbeat/` | device | last_seen_at + app_version |

**Register body:**

```json
{
  "id": "device-uuid-from-client",
  "name": "Kitchen Hot 1",
  "device_type": "KITCHEN",
  "kitchen_station_code": "HOT",
  "app_version": "1.0.0"
}
```

Ответ включает device token (показать один раз) и назначенную роль.

**Правила:**

- `KITCHEN` без station → 400.
- Повторная регистрация того же `id` — обновление метаданных, не дубль записи.

---

## 4. Menu

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| GET | `/menu/` | OPERATOR, KITCHEN(read) | Сводный snapshot: categories + products + availability |
| GET | `/menu/categories/` | OPERATOR | Список |
| POST | `/menu/categories/` | OPERATOR | Создание |
| PATCH | `/menu/categories/{id}/` | OPERATOR | Изменение |
| GET | `/menu/products/` | OPERATOR | Список |
| POST | `/menu/products/` | OPERATOR | Создание |
| PATCH | `/menu/products/{id}/` | OPERATOR | Изменение цены/станции/флагов |
| GET | `/menu/stations/` | auth | Кухонные направления |
| POST | `/menu/stations/` | OPERATOR/ADMIN | Новая станция |
| PUT | `/menu/products/{id}/availability/` | OPERATOR | Стоп-лист |

`GET /menu/?since_version=` — инкрементальная синхронизация справочника по `version`.

Каждое изменение меню публикует `server_events` типа `MENU_*`.

---

## 5. Promotions

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| GET | `/promotions/` | OPERATOR | Список |
| POST | `/promotions/` | OPERATOR | Создание |
| GET | `/promotions/{id}/` | OPERATOR | Детали |
| PATCH | `/promotions/{id}/` | OPERATOR | Редактирование |

Кухня — **403**.

Изменение акции не ретроактивно для заказов (снимки).

---

## 6. Customers & Loyalty

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| GET | `/customers/` | OPERATOR | Поиск (phone, name) |
| POST | `/customers/` | OPERATOR | Создание + выпуск QR |
| GET | `/customers/{id}/` | OPERATOR | Карточка |
| POST | `/customers/scan/` | OPERATOR | `{ "qr_token": "..." }` |
| GET | `/customers/{id}/loyalty/` | OPERATOR | Баланс + последние tx + personal promos |
| POST | `/customers/{id}/loyalty/redeem/` | OPERATOR | Списание (через LoyaltyService) |
| POST | `/customers/{id}/loyalty/adjust/` | OPERATOR/ADMIN | Ручная корректировка с reason |

Начисление за заказ — **не** отдельный публичный «нажми и начисли», а следствие `ORDER_COMPLETED` внутри сервиса (с идемпотентным `operation_id`).

---

## 7. Orders

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| GET | `/orders/` | OPERATOR | Фильтры по статусу, дате, source |
| POST | `/orders/` | OPERATOR | Создание внутреннего заказа |
| GET | `/orders/{id}/` | OPERATOR | Детали + items + events |
| POST | `/orders/{id}/cancel/` | OPERATOR | Отмена (событие) |
| POST | `/orders/{id}/items/` | OPERATOR | ITEM_ADDED после создания |
| POST | `/orders/{id}/items/{item_id}/cancel/` | OPERATOR | ITEM_CANCELLED |
| POST | `/orders/{id}/complete/` | OPERATOR | Выдача → COMPLETED |
| POST | `/orders/{id}/confirm-payment/` | OPERATOR | Явное подтверждение оплаты |

### 7.1. Create order body

```json
{
  "operation_id": "uuid",
  "id": "order-uuid",
  "customer_id": null,
  "comment": "",
  "payment_confirmed": true,
  "bonus_to_spend": "0.00",
  "promotion_ids": [],
  "items": [
    {
      "id": "item-uuid",
      "product_id": "uuid",
      "quantity": 1,
      "comment": ""
    }
  ]
}
```

Сервер:

1. Валидирует idempotency `operation_id`.
2. Требует `payment_confirmed=true` для `payment_status=PAID`.
3. Вызывает `OrderProcessingService` + `PricingService`.
4. Пишет snapshots, events, server_events.
5. Возвращает полный order DTO.

### 7.2. Order DTO (эскиз)

```json
{
  "id": "...",
  "number": 105,
  "source": "INTERNAL_OPERATOR",
  "payment_status": "PAID",
  "cooking_status": "NEW",
  "subtotal": "40.00",
  "discount_total": "0.00",
  "bonus_spent": "0.00",
  "total": "40.00",
  "items": [
    {
      "id": "...",
      "product_id": "...",
      "product_name_snapshot": "Суп",
      "unit_price_snapshot": "10.00",
      "kitchen_station_code": "HOT",
      "quantity": 1,
      "status": "NEW"
    }
  ],
  "events": []
}
```

---

## 8. Order Sources (import)

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| GET | `/order-sources/` | OPERATOR/ADMIN | Список источников |
| GET | `/order-sources/{id}/status/` | OPERATOR/ADMIN | Состояние адаптера |
| POST | `/order-sources/import/` | system/ADMIN | Импорт внешнего заказа |

**Import body:**

```json
{
  "source_code": "EXTERNAL_DATABASE",
  "external_id": "EXT-99881",
  "external_status": "PAID",
  "payment_status": "PAID",
  "received_at": "2026-11-30T12:00:00Z",
  "customer": { "phone": "+7...", "external_ref": "..." },
  "items": [
    { "external_product_code": "SKU-1", "quantity": 2, "price": "15.00", "name": "..." }
  ],
  "bonuses_already_accrued": false,
  "raw": {}
}
```

Ответы:

- `201 Created` — новый order.
- `200 OK` + `import_status=DUPLICATE` — повтор, существующий `order_id`.
- `422` — не удалось сопоставить товары.

Защита: unique `(source, external_id)`.

---

## 9. Kitchen

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| GET | `/kitchen/orders/` | KITCHEN | Активные позиции **только своей станции** |
| GET | `/kitchen/orders/history/` | KITCHEN | История цеха |
| POST | `/kitchen/items/{id}/status/` | KITCHEN | Смена статуса позиции |

**Status body:**

```json
{
  "operation_id": "uuid",
  "status": "ACCEPTED",
  "at": "2026-11-30T12:01:00Z"
}
```

Сервер проверяет:

- устройство KITCHEN;
- `item.kitchen_station == device.kitchen_station`;
- допустимый переход статусов;
- идемпотентность `operation_id`.

Затем: `order_events` + пересчёт order status + `server_events` (OPERATOR + station scope).

Запрещено с кухни: меню, цены, акции, посетители, бонусы, создание заказов.

---

## 10. Sync

| Method | Path | Роль | Описание |
|--------|------|------|----------|
| POST | `/sync/push/` | device | Пакет локальных операций |
| GET | `/sync/pull/` | device | События после cursor |
| POST | `/sync/ack/` | device | Подтверждение обработки |

Подробный контракт — `SYNC.md`. Краткие эскизы:

### Push

```json
{
  "device_id": "uuid",
  "operations": [
    {
      "id": "op-uuid",
      "type": "ORDER_CREATE",
      "payload": {},
      "client_timestamp": "..."
    }
  ]
}
```

### Pull

```http
GET /sync/pull/?after_seq=1200&limit=100
```

```json
{
  "events": [
    {
      "id": "evt-uuid",
      "seq": 1201,
      "type": "ITEM_READY",
      "payload": {},
      "created_at": "..."
    }
  ],
  "server_time": "..."
}
```

### Ack

```json
{
  "device_id": "uuid",
  "acked_seqs": [1201, 1202],
  "acked_event_ids": ["evt-uuid"]
}
```

---

## 11. WebSocket

**URL:** `ws://<server-ip>:8000/ws/sync/?device_id=<uuid>`  
Auth: token query/header.

**Server → client:**

```json
{
  "type": "server_event",
  "event": { "id": "...", "seq": 1201, "type": "ORDER_CREATED", "payload": {} }
}
```

**Client → server:** optional ping / ack hints (основной ack — HTTP).

При reconnect клиент обязан сделать `pull?after_seq=last`.

---

## 12. Матрица доступа (сводка)

| Ресурс | OPERATOR | KITCHEN | Notes |
|--------|----------|---------|-------|
| Auth | ✓ | ✓ | |
| Devices register/heartbeat | ✓ | ✓ | list — operator |
| Menu write | ✓ | ✗ | read optional |
| Promotions | ✓ | ✗ | |
| Customers/Loyalty | ✓ | ✗ | |
| Orders create/cancel/complete | ✓ | ✗ | |
| Kitchen status | ✗* | ✓ | *operator видит статусы через orders |
| Sync push/pull/ack | ✓ | ✓ | payload ограничен ролью |
| Order import | ADMIN/system | ✗ | |

\* Оператор наблюдает готовность через `/orders/`, не через kitchen mutation API.

---

## 13. Версионирование API

- Префикс `/api/v1/` обязателен.
- Breaking changes — только `/api/v2/`.
- Аддитивные поля в DTO допустимы в v1 при backward-compatible клиентах.
- Изменения контрактов документируются вместе с миграциями моделей.
