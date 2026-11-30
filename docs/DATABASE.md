# Модели данных и схема БД

**Версия:** 1.0  
**Основание:** PROJECT_SPEC.md §6–9, §13  
**СУБД сервера:** PostgreSQL  
**СУБД устройств:** SQLite (Room)

---

## 1. Общие соглашения

| Правило | Реализация |
|---------|------------|
| Первичный ключ | `UUID` (`uuid.uuid4`) для всех бизнес-сущностей |
| Деньги | `DecimalField(max_digits=12, decimal_places=2)` — без float |
| Время | `DateTimeField` в UTC; на клиенте отображение локальное |
| Soft-delete | Исторические сущности не удаляются физически (`is_active` / статусы) |
| Версии справочников | `version` (монотонный int) + `updated_at` для меню/акций |
| Аудит | Критические действия → `audit_logs` |
| Имена таблиц | snake_case, соответствуют §13 |

### 1.1. Базовые абстракции Django

```text
UUIDModel          — id = UUIDField(primary_key=True)
TimeStampedModel   — created_at, updated_at
VersionedModel     — version, updated_at (increment on save)
```

---

## 2. ER-обзор (логические связи)

```text
users ──┬── roles
        └── (operator actions → audit_logs)

devices ── device_permissions
devices ── kitchen_stations (nullable, for KITCHEN)
devices ── device_sync_state
devices ── sync_operations (origin_device)

kitchen_stations ── products
categories ── products
products ── product_availability

promotions ── promotion_products ── products
promotions ── promotion_categories ── categories

customers ── loyalty_cards
customers ── loyalty_transactions
customers ── orders (nullable)

order_sources ── orders
order_sources ── external_order_mappings
order_sources ── order_import_logs

orders ── order_items ── kitchen_stations (snapshot + FK)
orders ── order_events
orders ── loyalty_transactions (optional link)

server_events ── (payload references entity UUIDs)
system_settings, loyalty_settings, audit_logs
```

---

## 3. Пользователи и устройства

### 3.1. `users` (accounts.User)

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| username | CharField unique | |
| password | hashed | Django hasher |
| full_name | CharField | |
| role | FK → roles | |
| is_active | bool | |
| created_at / updated_at | datetime | |

### 3.2. `roles`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| code | CharField unique | `ADMIN`, `OPERATOR`, `KITCHEN` |
| name | CharField | |
| permissions | JSON / M2M | Набор permission codes |

Стартовые роли: OPERATOR, KITCHEN (ADMIN — для обслуживания Mini PC).

### 3.3. `devices`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | UUID устройства |
| name | CharField | Человекочитаемое имя |
| device_type | CharField | `OPERATOR`, `KITCHEN`, `KIOSK` (future) |
| role | FK → roles | |
| kitchen_station | FK → kitchen_stations, null | Обязателен для KITCHEN |
| auth_token_hash | CharField | Хеш device token |
| is_active | bool | |
| last_seen_at | datetime null | Heartbeat |
| registered_at | datetime | |
| app_version | CharField null | |
| meta | JSONField default={} | Модель планшета и т.п. |

**Инварианты:**

- `device_type=KITCHEN` ⇒ `kitchen_station` NOT NULL.
- Нельзя жёстко лимитировать количество устройств на уровне схемы.

### 3.4. `device_permissions`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| device | FK → devices | |
| permission_code | CharField | напр. `kitchen.item.cancel` |
| granted | bool | |

Позволяет точечно включать отмену позиции на конкретном кухонном устройстве.

---

## 4. Меню и кухня

### 4.1. `kitchen_stations`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| code | CharField unique | `HOT`, `COLD`, `GRILL`, … |
| name | CharField | |
| sort_order | int | |
| is_active | bool | |
| version / updated_at | | |

Сид первой версии: HOT, COLD, GRILL. Добавление новых станций — только данные, без миграции логики.

### 4.2. `categories`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| name | CharField | |
| description | TextField blank | |
| image_url / image | | локальный URL медиа |
| sort_order | int | |
| is_active | bool | |
| version | int | |
| updated_at | datetime | |

### 4.3. `products`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| name | CharField | |
| description | TextField blank | |
| image | | |
| price | Decimal | |
| category | FK → categories | |
| kitchen_station | FK → kitchen_stations | |
| prep_time_minutes | int null | |
| is_active | bool | Скрытие из каталога |
| is_orderable | bool | Доступность для заказа (базовый флаг) |
| version | int | |
| updated_at | datetime | |

**Запрет физического удаления** продуктов, участвовавших в `order_items` (DB constraint на уровне приложения + защита в service).

### 4.4. `product_availability` (стоп-лист)

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| product | OneToOne / FK unique → products | |
| is_available | bool | |
| reason | CharField blank | |
| updated_at | datetime | |
| updated_by | FK → users null | |
| updated_by_device | FK → devices null | |

Эффективная доступность = `product.is_active AND product.is_orderable AND availability.is_available`.  
Уже отправленные на кухню позиции **не** меняются при стоп-листе.

---

## 5. Акции

### 5.1. `promotions`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| name | CharField | |
| description | TextField blank | |
| promo_type | CharField | см. enum ниже |
| discount_value | Decimal | % или фиксированная сумма |
| starts_at / ends_at | datetime null | |
| is_active | bool | |
| constraints | JSONField | лимиты применения |
| version / updated_at | | |

`promo_type`:

- `PERCENT`
- `FIXED`
- `PRODUCT`
- `CATEGORY`
- `CUSTOMER_PERSONAL`

### 5.2. `promotion_products` / `promotion_categories`

Связующие таблицы M2M с UUID PK (для sync).

Применение акции к заказу фиксируется **снимком** в order / order_item, не живой ссылкой на текущую акцию как источник цены.

---

## 6. Посетители и лояльность

### 6.1. `customers`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| name | CharField | |
| phone | CharField indexed | |
| card_status | CharField | `ACTIVE`, `BLOCKED`, `INACTIVE` |
| registered_at | datetime | |
| is_active | bool | |

### 6.2. `loyalty_cards`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| customer | OneToOne → customers | |
| qr_token | CharField unique | Случайный токен, **без** ПДн в QR |
| issued_at | datetime | |
| is_active | bool | |

### 6.3. `loyalty_transactions`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | **идемпотентный ключ операции** |
| customer | FK | |
| order | FK null | |
| tx_type | CharField | `ACCRUAL`, `REDEMPTION`, `ADJUSTMENT`, `REVERSAL` |
| amount | Decimal | знак по типу или всегда >0 + direction |
| balance_after | Decimal | денормализация для аудита |
| reason | CharField | |
| source | CharField | `INTERNAL`, `EXTERNAL_IMPORT`, … |
| external_operation_id | CharField null | защита от двойного начисления из внешней системы |
| created_at | datetime | |
| created_by_device | FK null | |
| created_by_user | FK null | |

**Инварианты:**

- Баланс **не** обновляется прямой записью поля `balance`.
- Баланс = сумма транзакций (или материализованное поле, обновляемое только в той же транзакции БД).
- Unique: `(source, external_operation_id)` где external_operation_id NOT NULL.
- Unique: `id` клиента/сервера гарантирует идемпотентность sync push.

Рекомендуется отдельное поле `customers.bonus_balance` как кэш, обновляемый **только** внутри `LoyaltyService` в одной DB-транзакции с вставкой `loyalty_transactions`.

### 6.4. `loyalty_settings`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | singleton / named profiles |
| accrual_percent | Decimal | |
| min_order_amount_for_accrual | Decimal | |
| max_redeem_percent | Decimal | |
| min_balance_to_redeem | Decimal | |
| allow_promo_with_bonuses | bool | |
| extra_rules | JSONField | |
| version / updated_at | | |

---

## 7. Заказы

### 7.1. `order_sources`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| code | CharField unique | `INTERNAL_OPERATOR`, `EXTERNAL_DATABASE`, `SELF_SERVICE_KIOSK` |
| name | CharField | |
| is_active | bool | |
| config | JSONField | параметры адаптера |

### 7.2. `orders`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | клиентский или серверный UUID |
| number | BigInteger / CharField | внутренний номер (последовательный на сервере) |
| source | FK → order_sources | |
| external_id | CharField null | |
| created_at | datetime | |
| created_by_device | FK → devices null | |
| created_by_user | FK → users null | |
| customer | FK → customers null | |
| payment_status | CharField | `PAID`, `UNPAID`, `REFUNDED`, `PARTIALLY_REFUNDED`, `UNKNOWN` |
| cooking_status | CharField | `NEW`, `IN_PROGRESS`, `PARTIALLY_READY`, `READY`, `COMPLETED`, `CANCELLED` |
| subtotal | Decimal | |
| discount_total | Decimal | |
| bonus_spent | Decimal | |
| total | Decimal | |
| comment | TextField blank | |
| payment_confirmed | bool | для INTERNAL: явное подтверждение оплаты оператором |
| pricing_snapshot | JSONField | применённые акции/правила |
| version | int | optimistic concurrency для агрегата (осторожно с event model) |

**Уникальность внешнего заказа:**  
`UniqueConstraint(fields=['source', 'external_id'], condition=external_id IS NOT NULL)`.

**Правило оплаты INTERNAL:**  
`payment_status=PAID` допустим только при `payment_confirmed=True`. Автоматически PAID при создании — запрещено.

### 7.3. `order_items`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| order | FK → orders | |
| product | FK → products | справочная связь |
| **product_name_snapshot** | CharField | неизменяемый снимок |
| **unit_price_snapshot** | Decimal | |
| **discount_snapshot** | Decimal | |
| **kitchen_station_snapshot_code** | CharField | |
| kitchen_station | FK → kitchen_stations | для маршрутизации |
| quantity | Decimal/int | |
| status | CharField | `NEW`, `ACCEPTED`, `PREPARING`, `READY`, `CANCELLED` |
| comment | TextField blank | |
| sort_order | int | |
| created_at | datetime | |

Снимки заполняются в `OrderProcessingService` в момент создания / добавления позиции.  
Изменение продукта позже не UPDATE'ит snapshots.

### 7.4. `order_events`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | идемпотентный id события |
| order | FK | |
| order_item | FK null | |
| event_type | CharField | см. ниже |
| payload | JSONField | |
| actor_device | FK null | |
| actor_user | FK null | |
| created_at | datetime | |
| sequence | BigInteger | порядок внутри заказа (опционально) |

Типы событий (минимум):

```text
ORDER_CREATED
ITEM_ADDED
ITEM_CANCELLED
ITEM_QUANTITY_CHANGED
ITEM_ACCEPTED
ITEM_PREPARING
ITEM_READY
ORDER_CANCELLED
ORDER_COMPLETED
PAYMENT_CONFIRMED
```

Статус заказа **вычисляется** из статусов позиций + terminal events (`ORDER_COMPLETED`, `ORDER_CANCELLED`), а не задаётся произвольно с кухни.

### 7.5. `external_order_mappings`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| source | FK → order_sources | |
| external_id | CharField | |
| order | FK → orders | |
| external_status | CharField | |
| received_at | datetime | |
| import_status | CharField | `RECEIVED`, `MAPPED`, `CREATED`, `DUPLICATE`, `FAILED` |
| raw_payload | JSONField | |

`UniqueConstraint(source, external_id)`.

### 7.6. `order_import_logs`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| source | FK | |
| external_id | CharField null | |
| status | CharField | |
| message | TextField | |
| payload | JSONField | |
| created_at | datetime | |

---

## 8. Синхронизация (серверные таблицы)

### 8.1. `server_events`

Глобальный append-only журнал для pull/WS.

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| seq | BigSerial / BigInteger unique | монотонный номер для pull cursor |
| event_type | CharField | `ORDER_*`, `MENU_*`, `LOYALTY_*`, … |
| entity_type | CharField | |
| entity_id | UUID | |
| payload | JSONField | |
| target_scope | CharField | `ALL`, `OPERATOR`, `STATION`, `DEVICE` |
| target_station | FK null | |
| target_device | FK null | |
| created_at | datetime | |

### 8.2. `sync_operations`

Серверный учёт принятых клиентских операций (идемпотентность push).

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | = client operation UUID |
| device | FK → devices | |
| operation_type | CharField | |
| entity_type / entity_id | | |
| status | CharField | `ACCEPTED`, `REJECTED`, `DUPLICATE` |
| error_code | CharField null | |
| received_at | datetime | |
| processed_at | datetime null | |
| request_hash | CharField null | опционально |

`id` уникален глобально ⇒ повторный push с тем же id возвращает прежний результат без повторного применения.

### 8.3. `device_sync_state`

| Поле | Тип | Описание |
|------|-----|----------|
| device | OneToOne → devices | |
| last_pulled_seq | BigInteger default 0 | |
| last_ack_seq | BigInteger default 0 | |
| last_push_at / last_pull_at | datetime null | |
| pending_conflict_count | int default 0 | |

---

## 9. Системные таблицы

### 9.1. `system_settings`

| Поле | Тип | Описание |
|------|-----|----------|
| key | CharField PK/unique | |
| value | JSONField | |
| updated_at | | |
| updated_by | FK null | |

### 9.2. `audit_logs`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| actor_user / actor_device | FK null | |
| action | CharField | |
| entity_type / entity_id | | |
| before / after | JSONField null | |
| created_at | | |
| ip / meta | | |

---

## 10. Локальная схема Room (Android)

Зеркалирует необходимые срезы, не полную серверную схему.

### 10.1. Общие сущности на всех устройствах роли

| Entity | OPERATOR | KITCHEN |
|--------|----------|---------|
| DeviceLocalConfig | ✓ | ✓ |
| SyncOperationEntity (outbox) | ✓ | ✓ |
| ServerEventCursor | ✓ | ✓ |
| KitchenStationEntity | ✓ | ✓ |
| Category / Product / Availability | ✓ | read-only subset optional |
| OrderEntity / OrderItemEntity | ✓ | только релевантные |
| OrderEventEntity | ✓ | ✓ (свои) |
| Customer / LoyaltyCard / Tx | ✓ | ✗ |
| PromotionEntity | ✓ | ✗ |

### 10.2. Outbox `sync_operations` (локально)

| Поле | Описание |
|------|----------|
| id | UUID операции |
| type | тип |
| payload_json | тело |
| status | `PENDING`, `IN_FLIGHT`, `ACKED`, `FAILED` |
| attempts | int |
| next_attempt_at | |
| created_at / updated_at | |
| last_error | |

### 10.3. Индексы Room (критичные)

- `order_items(kitchen_station_id, status)`
- `orders(cooking_status, created_at)`
- `sync_operations(status, next_attempt_at)`
- `loyalty_cards(qr_token)`
- `products(category_id, is_active)`

---

## 11. Целостность заказов — правила

1. Создание заказа и позиций — одна DB-транзакция + запись `ORDER_CREATED` + `server_events`.
2. Снимки цен/названий/станций обязательны до commit.
3. После отправки на кухню изменение состава только через события `ITEM_*`, не silent UPDATE.
4. Пересчёт `orders.cooking_status`:

```text
все CANCELLED           → CANCELLED (если order cancelled)
есть незавершённые      → NEW / IN_PROGRESS / PARTIALLY_READY
все READY|CANCELLED
  и ≥1 READY            → READY
ORDER_COMPLETED event   → COMPLETED
```

5. Бонусы: начисление только после COMPLETED (и правил settings); ключ операции уникален.
6. Импорт: сначала mapping uniqueness, потом create; при дубликате — `import_status=DUPLICATE`, новый order не создаётся.

---

## 12. Диаграмма статусов

```text
Order cooking_status:
NEW → IN_PROGRESS → PARTIALLY_READY → READY → COMPLETED
                 ↘                 ↘
                  CANCELLED ← ← ← ←

Item status:
NEW → ACCEPTED → PREPARING → READY
  ↘     ↘          ↘
   CANCELLED ← ← ← ←
```

`payment_status` ортогонален этой машине.

---

## 13. Соответствие таблиц спецификации §13

| Спека | Модель / таблица |
|-------|------------------|
| users, roles, devices, device_permissions | ✓ |
| categories, products, kitchen_stations, product_availability | ✓ |
| promotions, promotion_products, promotion_categories | ✓ |
| customers, loyalty_cards, loyalty_transactions, loyalty_settings | ✓ |
| orders, order_items, order_events, order_sources, external_order_mappings, order_import_logs | ✓ |
| sync_operations, server_events, device_sync_state | ✓ |
| system_settings, audit_logs | ✓ |

Дополнительно (не противоречит спеке): кэш `customers.bonus_balance`, `orders.pricing_snapshot`, `orders.payment_confirmed`.
