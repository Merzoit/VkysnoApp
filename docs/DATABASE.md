# Модели данных и схема БД

**Версия:** 1.2  
**Основание:** PROJECT_SPEC.md v2.2  
**СУБД сервера:** PostgreSQL  
**СУБД устройств:** SQLite (Room)

---

## 1. Разделение MVP и будущего

### Схема MVP (реализуется)

Пользователи/устройства, меню, акции, клиенты/лояльность, заказы оператора, sync, audit, settings, pairing codes.

### Не создавать в миграциях MVP

- `order_sources` как таблица будущих кодов
- `external_order_mappings`, `order_import_logs`
- поле `orders.external_id` и unique (source, external_id)
- любые таблицы сопоставления внешних SKU

### Расширяемость без лишних таблиц

- `orders.source` — `CharField`, в MVP всегда `INTERNAL_OPERATOR`
- Интерфейс адаптера + `CreateOrderCommand` (см. ORDER_PROCESSING.md)
- При реальной интеграции — отдельные миграции под нужные поля/таблицы

---

## 2. Общие соглашения

| Правило | Реализация |
|---------|------------|
| PK | UUID |
| Деньги | integer kopecks (`PositiveIntegerField`), без float/Decimal |
| Время | UTC |
| Soft-delete | нет физического удаления исторических сущностей |
| Версии меню | `version` + `updated_at` |
| Аудит | `audit_logs` + поля оплаты на заказе |

---

## 3. ER (MVP)

```text
users ── roles
users ── device_pairing_codes (created_by)
devices ── device_permissions
devices ── kitchen_stations (null unless KITCHEN)
devices ── device_sync_state
devices ── sync_operations

kitchen_stations ── products
categories ── products
products ── product_availability

promotions ── promotion_products / promotion_categories

customers ── loyalty_cards
customers ── loyalty_transactions
customers ── orders (nullable)
orders.payment_confirmed_by → users

orders ── order_items ── kitchen_stations
orders ── order_events
orders.source = CharField ('INTERNAL_OPERATOR')

server_events, system_settings, audit_logs, loyalty_settings
```

---

## 4. Пользователи и устройства

### `users` / `roles`

Как ранее: ADMIN, OPERATOR, KITCHEN. Пароль — hashed.

### `device_pairing_codes` (MVP)

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| code_hash | CharField | хеш одноразового кода |
| device_type | CharField | `OPERATOR` / `KITCHEN` |
| kitchen_station | FK null | обязателен для KITCHEN |
| role | FK → roles | |
| expires_at | datetime | |
| used_at | datetime null | |
| used_by_device | FK null | |
| created_by | FK → users | ADMIN |
| created_at | datetime | |
| is_revoked | bool | |

Код одноразовый: после успешного pair или expiry / revoke — недействителен.

### `devices`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| name | CharField | |
| device_type | CharField | MVP: `OPERATOR`, `KITCHEN` |
| role | FK | |
| kitchen_station | FK null | обязателен для KITCHEN |
| auth_token_hash | CharField | хеш Device Token |
| token_revoked_at | datetime null | |
| is_active | bool | |
| last_seen_at | datetime null | |
| registered_at | datetime | |
| app_version | CharField null | |
| meta | JSONField | |

Инварианты: KITCHEN ⇒ station NOT NULL; нет жёсткого лимита «4».

### `device_permissions`

Точечные права (например `kitchen.item.cancel`).

---

## 5. Меню (реализовано в `apps.menu`)

`kitchen_stations` — существующая модель (сид HOT, COLD, GRILL).

### `menu_menucategory` (`MenuCategory`)

| Поле | Тип |
|------|-----|
| id | UUID PK |
| name | CharField |
| description | Text blank |
| image_url | URL blank |
| sort_order | PositiveInt |
| is_active | bool |
| version | PositiveInt |
| created_at / updated_at | datetime |

### `menu_product` (`Product`)

| Поле | Тип |
|------|-----|
| id | UUID PK |
| category | FK → MenuCategory |
| name | CharField |
| description | Text blank |
| **price** | PositiveInt — **копейки** (не float, не Decimal) |
| image_url | URL blank |
| kitchen_station | FK → KitchenStation |
| prep_time_minutes | PositiveInt null |
| sort_order | PositiveInt |
| is_active | bool |
| is_available | bool — временная недоступность (стоп-лист на уровне поля) |
| version | PositiveInt |
| created_at / updated_at | datetime |

Отдельная таблица `product_availability` — **после** menu foundation (расширение без смены PK/связей).  
Продукты из заказов физически не удаляются (enforce на этапе заказов).

---

## 6. Акции

`promotions`, `promotion_products`, `promotion_categories` — как в спеке.  
Применение фиксируется снимком в заказе.

---

## 7. Лояльность

`customers`, `loyalty_cards` (qr_token), `loyalty_transactions`, `loyalty_settings`.

Баланс не обновляется прямой записью; только через транзакции в `LoyaltyService`.  
`customers.bonus_balance` — кэш, обновляемый в той же DB-транзакции.

Поля «внешнего» происхождения (`external_operation_id` и т.п.) **не добавлять в MVP**.

---

## 8. Заказы (MVP)

### `orders`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | клиентский UUID; идемпотентность |
| number | BigInteger unique | `nextval(orders_order_number_seq)` |
| source | CharField | MVP: `INTERNAL_OPERATOR` |
| create_operation_id | UUID unique | идемпотентность create |
| create_request_hash | CharField(64) | hash нормализованного create payload |
| created_at | datetime | серверное время accept (canonical) |
| client_created_at | datetime null | время локального создания на планшете |
| created_by_device | FK null | |
| created_by_user | FK null | |
| customer | FK null | (позже) |
| payment_status | CharField | PAID / UNPAID |
| cooking_status | CharField | NEW / IN_PROGRESS / READY / CANCELLED |
| subtotal / discount_total / bonus_spent / total | int (kopecks) | |
| comment | TextField blank | |
| menu_version_snapshot | int | версия меню на момент локального создания |
| pricing_snapshot | JSONField | акции/правила |
| **payment_method** | CharField blank | аудит |
| **payment_reference** | CharField blank | |
| **paid_at** | datetime null | |
| **payment_confirmed_by** | FK users null | |
| **payment_confirmation_source** | CharField | MVP: `OPERATOR_MANUAL` (пусто пока не подтверждено) |
| payment_operation_id | UUID unique null | идемпотентность confirm-payment |
| payment_request_hash | CharField(64) blank | hash нормализованного confirm payload |

Идемпотентность create: `orders.id` + `create_operation_id` + `create_request_hash`.

**Нет в MVP:** `external_id`, FK на таблицу источников, import mapping.

### `order_items`

| Поле | Тип | Описание |
|------|-----|----------|
| id | UUID PK | |
| order | FK | |
| product | FK null SET_NULL | справочная связь |
| product_name_snapshot | CharField | |
| unit_price_snapshot | int (kopecks) | |
| discount_snapshot | int (kopecks) | |
| kitchen_station_snapshot_code | CharField | независимо от FK |
| kitchen_station | FK null SET_NULL | маршрутизация |
| menu_version_snapshot | int | |
| quantity | int/Decimal | |
| status | CharField | NEW / PREPARING / READY / CANCELLED |
| comment | TextField blank | |
| created_at | datetime | |

Снимки неизменяемы после accept. Сервер не делает silent UPDATE цены при sync.

### `order_events`

Типы: `ORDER_CREATED`, `ITEM_STATUS_CHANGED`, `ORDER_CANCELLED`, `PAYMENT_CONFIRMED`, …  

`OrderEvent.operation_id` / `request_hash` — для реальных `ITEM_STATUS_CHANGED`.

Отдельная таблица `kitchen_status_idempotency_receipts`: unique `operation_id`, `request_hash`, FK `order_item`, `target_status`, `status_changed` — покрывает и no-op status requests.

Статус cooking заказа пересчитывается из статусов items.

---

## 9. Sync / system (MVP)

`server_events`, `sync_operations`, `device_sync_state`, `system_settings`, `audit_logs` — как в архитектуре sync.

В `audit_logs` обязательно фиксировать подтверждение оплаты (и/или дублировать ключевые поля на `orders`).

---

## 10. Room (Android)

| Entity | OPERATOR | KITCHEN |
|--------|----------|---------|
| DeviceLocalConfig (incl. device token) | ✓ | ✓ |
| SyncOperation outbox | ✓ | ✓ |
| Menu / stations | ✓ | read-only names as needed |
| Orders / items / events | ✓ | свои station |
| Customers / loyalty / promotions | ✓ | ✗ |

Локальный снимок заказа до sync обязан включать: name, price, discount, station, menu_version, client_created_at.

---

## 11. Инварианты целостности

1. Create + items + ORDER_CREATED + server_events — одна транзакция.  
2. Снимки обязательны до commit.  
3. После кухни — только события, не silent rewrite.  
4. Бонус redeem только online на сервере.  
5. PAID только после серверной записи аудита оплаты.  
6. Повтор ORDER_CREATE с тем же id — без второго заказа.

---

## 12. После MVP (справочно, не мигрировать сейчас)

При появлении внешней системы / kiosk допускается добавить:

- расширение `source` новыми кодами;
- `external_id` + unique (source, external_id);
- mapping / import log таблицы;
- адаптер → CreateOrderCommand.

Ядро `orders` / kitchen / sync при этом не переписывается.

---

## 13. Соответствие спеке §13 (MVP)

| Сущность | Статус |
|----------|--------|
| users, roles, devices, device_permissions | ✓ |
| device_pairing_codes | ✓ (уточнение регистрации) |
| categories, products, kitchen_stations, product_availability | ✓ |
| promotions + M2M | ✓ |
| customers, loyalty_* | ✓ |
| orders, order_items, order_events | ✓ (`source` field) |
| sync_*, system_settings, audit_logs | ✓ |
| order_sources table / external_* | **не в MVP** |
