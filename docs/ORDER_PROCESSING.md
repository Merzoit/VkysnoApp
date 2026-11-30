# Обработка заказов (Order Processing)

**Версия:** 1.1  
**Основание:** PROJECT_SPEC.md v2.2  
**MVP:** только `INTERNAL_OPERATOR`

---

## 1. Цель

Полный жизненный цикл **внутреннего** заказа: создание → валидация → расчёт → оплата (аудит) → скидки/бонусы → split по станциям → события → статусы кухни → завершение.

Будущие источники подключаются адаптером в тот же `CreateOrderCommand` → `OrderProcessingService` без переписывания ядра.

---

## 2. Участники

| Компонент | Роль |
|-----------|------|
| Operator Android | Черновик, локальный снимок, outbox |
| `OrderProcessingService` | Create и оркестрация |
| `PricingService` | Суммы, скидки, учёт бонусов к сумме |
| `LoyaltyService` | Redeem (online) / Accrual (после COMPLETED) |
| `PaymentConfirmationService` | PAID + audit |
| `KitchenDispatchService` | События по station |

---

## 3. CreateOrderCommand (канон)

```text
operation_id, order_id
source = INTERNAL_OPERATOR          # сервер фиксирует в MVP
device_id, user_id, customer_id?
comment
client_created_at, menu_version
bonus_to_spend                      # 0 если нет подтверждённого redeem
promotion_ids[]
items[]: item_id, product_id, quantity, comment, client_snapshot
  snapshot: name, unit_price, discount, kitchen_station_code, menu_version
```

После MVP адаптер может добавить поля расширения (external refs и т.д.) — **не в схеме MVP**.

---

## 4. Жизненный цикл (MVP)

```text
DRAFT (local)
  → ORDER_CREATE sync/API
  → NEW (cooking), payment обычно UNPAID
  → [optional] CONFIRM_PAYMENT → PAID + audit
  → kitchen ITEM_ACCEPTED / PREPARING / READY
  → cooking PARTIALLY_READY / READY
  → ORDER_COMPLETE → COMPLETED + loyalty accrual
  или ORDER_CANCEL → CANCELLED
```

Оплата ортогональна cooking: заказ может готовиться будучи UNPAID или PAID (по правилам зала); PAID не выставляется молча при create.

---

## 5. Алгоритм create (сервер)

Одна DB-транзакция:

1. **Idempotency** — operation_id / order_id.  
2. **Auth** — User JWT OPERATOR + active Device Token.  
3. **Validate items** — products exist; quantity > 0.  
4. **Bonus gate** — если `bonus_to_spend > 0`: только при уже выполненном/вложенном server redeem; иначе reject. Offline redeem невозможен.  
5. **Price check** — сравнить client_snapshot с каталогом и menu_version (см. конфликты). Client prices never used for totals.  
6. **PricingService** — итоги из `Product.price` (kopecks), pricing_snapshot.  
7. **Persist** orders/items со snapshots (name, price, discount, station, menu_version); `source=INTERNAL_OPERATOR`; `client_created_at`; `create_request_hash`.  
8. **Events** ORDER_CREATED (+ server_events по station — позже).  
9. **Number** — PostgreSQL sequence `orders_order_number_seq` (не MAX+1).  
10. Commit → WS notify (позже).

`payment_status` при create: по умолчанию `UNPAID` (или UNKNOWN), **не** PAID от client flag.

---

## 6. Конфликт цен / menu_version

Сервер не принимает клиентские цены как истину без проверки.

| Результат проверки | Действие |
|--------------------|----------|
| Совпадение | Accept |
| Расхождение | `MENU_VERSION_STALE` / `PRICE_CONFLICT`; заказ не создаётся; локально остаётся pending до решения оператора |
| Повтор уже accepted | Вернуть существующий заказ без пересчёта |

Опциональное явное подтверждение «зафиксировать клиентский снимок» — отдельный флаг операции с аудитом (если понадобится продуктово); по умолчанию MVP — reject на conflict.

После accept snapshots **immutable**: поздний sync/меню их не UPDATE'ит.

---

## 7. Оплата

### Ручное подтверждение (MVP)

`POST .../confirm-payment/` → `PaymentConfirmationService`:

- Проверка роли пользователя (не device-only).  
- Запись: `payment_method`, `payment_reference?`, `paid_at`, `payment_confirmed_by`, `payment_confirmation_source=OPERATOR_MANUAL`.  
- `payment_status=PAID`, event `PAYMENT_CONFIRMED`, audit_logs.  

Клиентский `payment_confirmed=true` без этого пути — **игнорируется** как доказательство.

### Доверенный внешний источник

`payment_confirmation_source=TRUSTED_EXTERNAL` — после MVP.

---

## 8. Скидки и бонусы

- Скидки: PricingService + snapshot в order/item.  
- Redeem: только online, транзакционно, до/в составе create с bonus_to_spend.  
- Accrual: после COMPLETED, идемпотентный operation id; если complete был offline в outbox — начисление выполняется при успешной обработке на сервере.  
- Заказ с неподтверждённым списанием бонусов **не принимается**.

---

## 9. Split по кухне (Stage 7.0 — multi-station)

Один `OrderItem` (коммерческая позиция) может порождать **несколько** независимых `KitchenTask` — по одной на каждую станцию из `Product.kitchen_stations` (M2M).

Пример: «Салат» → HOT + COLD ⇒ 1 OrderItem + 2 KitchenTask.

- Создание задач атомарно в той же транзакции, что и заказ.
- WebSocket: каждая станция получает только свои задачи (`kitchen_station_{id}`).
- Legacy `OrderItem.kitchen_station` / `kitchen_station_snapshot_code` — primary (первая по `sort_order`) для совместимости Android; не удалены.
- Клиентский `client_snapshot.kitchen_station_code` должен входить в набор станций продукта; сервер всё равно создаёт задачи по актуальному M2M из БД.

Для оператора заказ остаётся единым.

---

## 10. Статусы

**KitchenTask (источник истины на кухне):**

```text
NEW → PREPARING | CANCELLED
PREPARING → READY | CANCELLED
```

Задачи одной позиции независимы: HOT READY не меняет COLD.

**OrderItem.status (агрегат задач):**
- все NEW → NEW;
- любой PREPARING → PREPARING;
- **READY только если все задачи READY**;
- все CANCELLED → CANCELLED;
- смесь READY/NEW/CANCELLED → PREPARING (не готовность);
- пустой список задач → NEW (никогда READY).

**Order.cooking_status:** агрегат из статусов позиций (`recompute_cooking_status`) — NEW · IN_PROGRESS · READY · CANCELLED.

Kitchen API:
- список/деталь/статус работают с `KitchenTask`;
- `GET/POST .../kitchen/items/<uuid>/` принимает **task id** или **order_item id** (только задача станции устройства);
- `.../kitchen/tasks/<task_id>/` — явный контракт;
- чужая станция → 404; `ITEM_STATUS_CHANGED` + idempotent `operation_id` (hash включает `task_id`).

Изменения состава после кухни (`ITEM_ADDED` / quantity) — следующие этапы.

---

## 11. Расширение после MVP

```text
ExternalAdapter.to_command(payload) → OrderProcessingService.create(command)
```

Без изменения kitchen dispatch и status machine.  
Таблицы импорта — только когда появится реальная система.

---

## 12. Связанные документы

`DATABASE.md`, `API.md`, `SYNC.md`, `ARCHITECTURE.md`, `SECURITY.md`
