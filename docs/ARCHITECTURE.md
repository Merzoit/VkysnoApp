# Архитектура Restaurant POS

**Версия:** 1.2  
**Основание:** PROJECT_SPEC.md v2.2  
**Статус:** ожидает подтверждения

---

## 1. Цели архитектуры

1. Local-First / Offline-First без зависимости от интернета.
2. В MVP заказы создаёт **только оператор** (`INTERNAL_OPERATOR`).
3. Единый `OrderProcessingService` — ядро, независимое от будущего источника.
4. Четыре планшета первой версии: OPERATOR, HOT, COLD, GRILL.
5. Целостность заказов: снимки цен, события, идемпотентность sync.
6. Расширяемость без переписывания ядра (адаптеры после MVP).

**Вне MVP:** `EXTERNAL_DATABASE`, `SELF_SERVICE_KIOSK`, import-таблицы/API/адаптеры.

---

## 2. Высокоуровневая схема

```text
┌──────────────────────────────────┐     ┌ · · · · · · · · · · · · · · · · · ┐
│  ИСТОЧНИК MVP                    │     ·  БУДУЩИЕ ИСТОЧНИКИ (после MVP)   ·
│  INTERNAL_OPERATOR               │     ·  EXTERNAL_DATABASE               ·
│  (оператор Android)              │     ·  SELF_SERVICE_KIOSK              ·
└────────────────┬─────────────────┘     ·  другие адаптеры                 ·
                 │                         └ · · · · · · ┬ · · · · · · · · · ┘
                 │ канонический CreateOrderCommand        │ (позже)
                 ▼                                        ▼
┌────────────────────────────────────────────────────────────────────────────┐
│                         MINI PC (локальный сервер)                          │
│  Django REST │ OrderProcessingService │ PricingService │ LoyaltyService     │
│  Channels WS │ Sync / Event Log       │ Device pairing │ Audit / Backup     │
│                              PostgreSQL                                     │
└───────────────────────────────┬────────────────────────────────────────────┘
                                │ LAN Wi‑Fi
        ┌───────────────┬───────┴────────┬────────────────┐
        ▼               ▼                ▼                ▼
 ┌────────────┐  ┌────────────┐  ┌────────────┐  ┌────────────┐
 │ OPERATOR   │  │ HOT        │  │ COLD       │  │ GRILL      │
 │ Android    │  │ KITCHEN    │  │ KITCHEN    │  │ KITCHEN    │
 │ Room+SQLite│  │ Room+SQLite│  │ Room+SQLite│  │ Room+SQLite│
 │ SyncManager│  │ SyncManager│  │ SyncManager│  │ SyncManager│
 └────────────┘  └────────────┘  └────────────┘  └────────────┘
```

Четыре устройства — **отдельные** планшеты. COLD и GRILL не объединяются.

---

## 3. Ключевые принципы

### 3.1. Offline-First

| Правило | Описание |
|---------|----------|
| Write-local-first | Действие пользователя → Room, затем outbox |
| Sync async | Сеть не блокирует UI (кроме запрещённых offline-операций) |
| Server authority | Финальные деньги, бонусы, статусы — на сервере |
| Visible sync state | Online/offline + pending count |

**Исключения MVP (требуют сервер):** списание бонусов; подтверждение оплаты с аудитом (см. SYNC / ORDER_PROCESSING).

### 3.2. Source-independent core

- Поле `orders.source` (`INTERNAL_OPERATOR` в MVP).
- Вход: `CreateOrderCommand` → `OrderProcessingService`.
- Будущий адаптер маппит внешний формат в тот же command.
- В MVP **нет** таблиц import/mapping и import API.

### 3.3. Event-sourced mutations + snapshots

Изменения заказа — через `order_events`.  
Позиции хранят неизменяемые снимки (имя, цена, скидка, станция, версия меню).

### 3.4. Idempotency

Каждая операция и событие — UUID. Повтор не создаёт дублей.

### 3.5. Device trust

Регистрация только через pairing code. User JWT ≠ Device Token.

---

## 4. Backend modules (MVP)

| App | Ответственность |
|-----|-----------------|
| `accounts` | Users, roles, User JWT |
| `devices` | Pairing codes, devices, device token, heartbeat, permissions |
| `menu` | Categories, products, availability |
| `kitchen_stations` | HOT / COLD / GRILL (+ будущие) |
| `promotions` | Акции |
| `customers` | Посетители, QR |
| `loyalty` | Транзакции бонусов, settings |
| `orders` | Orders, items, events, OrderProcessingService, `source` field |
| `synchronization` | sync_operations, server_events, device_sync_state |
| `audit` | Audit logs (в т.ч. оплата) |
| `system_settings` | Системные настройки |

Отдельное Django-приложение `order_sources` и таблицы импорта в MVP **не нужны**. Константа источника — в домене orders.

### Доменные сервисы

```text
OrderProcessingService
PricingService
LoyaltyService
SyncOrchestrator
KitchenDispatchService
DeviceAuthService          # pairing, token issue/revoke
PaymentConfirmationService # аудит оплаты, RBAC
```

---

## 5. Потоки (MVP)

### 5.1. Создание заказа

```text
Operator UI → Room (локальный снимок) → outbox
           → sync push / POST /orders/
           → OrderProcessingService
           → orders + items + events + server_events
           → WS/pull → HOT / COLD / GRILL (по station)
```

Кухня видит заказ только после server accept.

### 5.2. Будущий источник (после MVP)

```text
Adapter → CreateOrderCommand → OrderProcessingService → тот же kitchen/sync
```

### 5.3. Статус кухни

```text
Kitchen UI → local + outbox → push → validate station/RBAC
          → order_event + rollup → notify OPERATOR
```

---

## 6. Android

Одно приложение; роль задаётся при pairing.

| Device | UI |
|--------|-----|
| OPERATOR | заказы, меню, акции, клиенты, лояльность, sync status |
| HOT / COLD / GRILL | board + history только своей станции |

Слои: Compose → Domain → Repository → Room / SyncManager / Retrofit / WS.  
UI не вызывает API напрямую.

---

## 7. Realtime

WebSocket ускоряет доставку; `server_events` + pull — источник восстановления.  
Periodic pull обязателен при «тихом» обрыве WS.

---

## 8. Безопасность (контур)

- Pairing code → device token; revoke.
- RBAC: kitchen без меню/лояльности/создания заказов.
- Аудит подтверждения оплаты.
- QR без ПДн; нет банковских данных.
- Backup PostgreSQL.

Детали: `SECURITY.md`.

---

## 9. Расширяемость

| Что | Как | MVP |
|-----|-----|-----|
| Новые станции / планшеты | данные + pairing | да |
| Новый источник заказов | Adapter → CreateOrderCommand | только контракт |
| EXTERNAL_DATABASE / Kiosk | адаптер (+ поля/таблицы при необходимости) | **нет** |

---

## 10. Соответствие

1. Нет пути «источник → кухня» в обход OrderProcessingService.  
2. Четыре отдельных планшета на схеме и в развёртывании.  
3. MVP не зависит от внешней БД и kiosk.  
4. Offline-first + запрет offline redeem.  
5. Снимки заказа не переписываются молча при sync.

Связанные docs: `DATABASE.md`, `API.md`, `SYNC.md`, `ORDER_PROCESSING.md`, `SECURITY.md`, `DEVELOPMENT_PLAN.md`.
