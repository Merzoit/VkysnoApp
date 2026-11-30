# Синхронизация и Offline-first

**Версия:** 1.0  
**Основание:** PROJECT_SPEC.md §2.3, §11, §18  
**Цель:** надёжная сходимость устройств без дублирования заказов, позиций, бонусов и кухонных карточек

---

## 1. Модель ответственности

| Компонент | Ответственность |
|-----------|-----------------|
| Room / SQLite | Единственное хранилище для UI и offline-работы |
| Repository | Читает/пишет Room; ставит операции в outbox |
| SyncManager | Единственный модуль сети sync (push/pull/ack/WS) |
| Server `sync_operations` | Идемпотентный приём клиентских операций |
| Server `server_events` | Append-only журнал для доставки и catch-up |
| `device_sync_state` | Cursor устройства (last pulled / acked seq) |

**Запрещено:** вызывать Retrofit из Compose/ViewModel в обход Repository+SyncManager для мутаций.

---

## 2. Сетевые сценарии (спека §2.3)

| Сценарий | Поведение |
|----------|-----------|
| **A** LAN есть, интернет нет | Полная работа: push/pull/WS внутри LAN |
| **B** Сервер недоступен | Локальные записи + outbox растёт; обмен заказами между планшетами невозможен; UI: Offline + pending count |
| **C** Нет сети на устройстве | Как B для этого устройства; после reconnect — полный catch-up |

Индикаторы UI (обязательны):

- Connected / Reconnecting / Offline
- Число `PENDING` + `FAILED` операций
- Время последней успешной sync

---

## 3. Outbox (клиент)

Каждая локальная мутация:

```text
1. BEGIN local transaction
2. Apply domain change to Room entities
3. Insert SyncOperation(status=PENDING, id=UUID)
4. COMMIT
5. Notify SyncManager (best-effort)
```

### 3.1. Поля SyncOperation

```text
id                UUID  — глобальный идемпотентный ключ
type              enum  — ORDER_CREATE, ITEM_STATUS, ...
payload_json      text
status            PENDING | IN_FLIGHT | ACKED | FAILED | DEAD
attempts          int
next_attempt_at   datetime
last_error        text?
created_at
depends_on_id     UUID? — опциональная цепочка
```

### 3.2. Отправка

```text
PENDING → IN_FLIGHT → (server ACCEPT) → ACKED
                   ↘ (network error) → PENDING (backoff)
                   ↘ (business reject) → FAILED / DEAD
```

Backoff: экспоненциальный с jitter (например 1s → 2s → 4s → … → cap 5 min).  
При старте приложения: сброс зависших `IN_FLIGHT` старше TTL обратно в `PENDING`.

### 3.3. Типы операций (v1)

| type | Кто шлёт | Серверный эффект |
|------|----------|------------------|
| `ORDER_CREATE` | OPERATOR | OrderProcessingService |
| `ORDER_CANCEL` | OPERATOR | event + status |
| `ORDER_COMPLETE` | OPERATOR | COMPLETED + loyalty accrual |
| `ORDER_CONFIRM_PAYMENT` | OPERATOR | payment_status |
| `ITEM_ADD` / `ITEM_CANCEL` / `ITEM_QTY` | OPERATOR | order_events |
| `ITEM_STATUS` | KITCHEN | item status + order rollup |
| `MENU_*` | OPERATOR | versioned menu write |
| `PROMOTION_*` | OPERATOR | promotions |
| `CUSTOMER_UPSERT` | OPERATOR | customers |
| `LOYALTY_REDEEM` / `LOYALTY_ADJUST` | OPERATOR | LoyaltyService |
| `AVAILABILITY_SET` | OPERATOR | стоп-лист |

---

## 4. Идемпотентность (защита от дублей)

### 4.1. Клиент → сервер (push)

1. Клиент всегда генерирует `operation.id` **до** локального commit.
2. Сервер: `INSERT sync_operations(id=...)`.  
   - Если PK conflict → операция уже обрабатывалась → вернуть сохранённый результат (`DUPLICATE` / cached response), **не** выполнять бизнес-логику снова.
3. Для заказов: `orders.id` тоже клиентский UUID; повтор `ORDER_CREATE` с тем же id не создаёт второй заказ.
4. Для внешних заказов: дополнительно `UNIQUE(source_id, external_id)`.

### 4.2. Сервер → клиент (pull / WS)

1. Каждое `server_events.id` уникально; `seq` монотонен.
2. Клиент хранит `applied_event_ids` (или достаточно cursor `last_seq` **если** применение строго по возрастанию seq без пропусков).
3. Рекомендация: применять по `seq` строго последовательно; пропуск → pull gap fill; дубликат `seq/id` → ignore.
4. Кухонные карточки ключуются по `order_item.id`, не по «номеру события» → повтор WS не клонирует UI.

### 4.3. Бонусы

```text
loyalty_transactions.id = operation_id
UNIQUE(source, external_operation_id) для внешних
Accrual на ORDER_COMPLETED: operation_id = f("accrual", order_id) — стабильный
```

Повтор complete/accrual не увеличивает баланс дважды.

### 4.4. Импорт

```text
try insert external_order_mappings(source, external_id)
on conflict → return existing order, import_status=DUPLICATE
else → OrderProcessingService.create(...)
```

---

## 5. Server Event Log

### 5.1. Назначение

- Real-time через WS
- Catch-up через pull
- Аудит доставки

### 5.2. Cursor

Устройство хранит `last_applied_seq`.  
`GET /sync/pull/?after_seq={last_applied_seq}`.

После успешного применения пакета:

```text
last_applied_seq = max(applied seq)
POST /sync/ack/ с acked_seqs
```

### 5.3. Targeting

| target_scope | Кто получает |
|--------------|--------------|
| `ALL` | Все активные устройства (редко: справочники глобальные) |
| `OPERATOR` | Все operator devices |
| `STATION` | Кухня конкретной станции |
| `DEVICE` | Одно устройство |

Фильтрация на сервере при pull/WS: устройство не получает чужие station events с полным payload чужих цехов (минимум — не для kitchen UI). Оператор получает агрегированные order events.

### 5.4. Меню vs заказы

| Домен | Стратегия sync |
|-------|----------------|
| Меню, акции, станции, settings | Versioned snapshots / version vectors; допускается upsert по entity id + version |
| Заказы | **Только события**; запрещён full replace заказа при каждом статусе |
| Лояльность | Транзакции append-only |

---

## 6. Алгоритм SyncManager (клиент)

```text
loop forever:
  if !network: wait; continue

  ensure WebSocket connected (optional parallel)

  # 1. PUSH
  ops = outbox.take_batch(limit=50) where status=PENDING and next_attempt_at <= now
  mark IN_FLIGHT
  response = POST /sync/push/{ ops }
  for each result:
    if ACCEPTED or DUPLICATE: mark ACKED; optionally apply server-normalized fields
    if REJECTED: mark FAILED; surface to UI
    if transport fail: mark PENDING; backoff

  # 2. PULL
  events = GET /sync/pull/?after_seq=cursor
  for event in events ordered by seq:
    if already applied: skip
    apply_to_room(event)  // transactional per event or per batch with all-or-nothing by seq range
    cursor = event.seq
  POST /sync/ack/

  # 3. WAIT
  wait for: timer | WS ping | outbox change | network restore
```

### 6.1. Применение события локально

```text
BEGIN
  insert into local_applied_events(event_id, seq) ON CONFLICT DO NOTHING
  if inserted:
    mutate projections (orders, items, menu...)
COMMIT
```

Идемпотентность на уровне «карточка кухни» = unique `order_item.id` в Room.

---

## 7. Конфликты

Система — single writer per aggregate на сервере после принятия операции. Конфликты возникают при:

### 7.1. Устаревшая меню-версия

Клиент шлёт изменение product с `base_version=5`, на сервере уже `6`.

- Решение v1: **server wins** на справочниках; reject с `VERSION_CONFLICT`; клиент pull'ит актуальную сущность и (опционально) предлагает повторить.

### 7.2. Два статуса позиции

Маловероятно (одна станция — один планшет), но:

- Сервер принимает только валидные переходы state machine.
- При конфликте: reject + вернуть канонический item status; клиент overwrite локальной проекции.

### 7.3. Offline заказ vs стоп-лист

Оператор создал заказ offline на блюдо, которое на сервере уже unavailable.

- Решение v1: заказ **принимается** (уже обещан гостю локально), пишется warning в audit; availability влияет только на **новые** UI-формы при наличии свежих данных.
- Альтернатива (флаг settings): reject — тогда операция FAILED и оператор видит ошибку после reconnect. Выбор зафиксировать на этапе реализации OrderProcessing; **по умолчанию — accept with warning**, чтобы offline не ломал принятый заказ.

### 7.4. Двойное списание бонусов offline

Два устройства теоретически (в v1 одно operator устройство, но архитектура готовится):

- Баланс проверяется и списывается **только на сервере** в транзакции.
- Локально UI может оптимистично показать списание; при reject — компенсация локальной проекции после pull.

---

## 8. Целостность заказов при sync

### 8.1. Создание

```text
Client:
  generate order.id, item.ids, operation.id
  save order locally as SYNC_PENDING
  outbox ORDER_CREATE

Server:
  idempotent by operation.id and order.id
  PricingService → snapshots
  split by kitchen_station
  ORDER_CREATED event + per-item visibility events
  server_events for OPERATOR + each STATION
```

Пока push не ACKED, оператор видит заказ локально с меткой «ожидает синхронизации».  
Кухня **не** увидит заказ до успешной обработки на сервере (в сценарии B/C это ожидаемо).

### 8.2. Статусы кухни

Не отправляется весь order JSON. Только:

```json
{
  "type": "ITEM_STATUS",
  "id": "op-uuid",
  "payload": {
    "order_id": "...",
    "item_id": "...",
    "status": "PREPARING"
  }
}
```

Сервер пишет `order_events`, обновляет item, пересчитывает order.cooking_status, публикует event.

### 8.3. Запрет silent mutation

После того как заказ попал на кухню, клиент не делает `UPDATE orders SET ...` пакетом полей.  
Любое изменение состава — отдельная операция/событие из списка спеки §9.5.

---

## 9. WebSocket + Pull: взаимодействие

```text
          ┌──────────┐
   WS ───►│ SyncMgr  │◄── HTTP pull (reconnect, gap, periodic)
          └────┬─────┘
               │ apply by seq/id
               ▼
             Room
```

Правила:

1. WS frame с `seq <= cursor` → ignore.
2. WS frame с `seq == cursor+1` → apply, bump cursor.
3. WS frame с `seq > cursor+1` → gap: не apply out-of-order; запустить pull.
4. Periodic pull каждые N секунд (например 15–30s) даже при «живом» WS.
5. Heartbeat device отдельно от sync cursor.

---

## 10. Восстановление после перезапуска

### Клиент

1. Открыть Room.
2. `IN_FLIGHT` старше timeout → `PENDING`.
3. Поднять cursor из `device_sync_state` локальной таблицы.
4. Запустить SyncManager.
5. Pull → Push → WS.

### Сервер

1. `server_events` и `sync_operations` персистентны.
2. Повтор клиента безопасен благодаря UUID PK.
3. Backup PostgreSQL включает sync-таблицы (иначе after restore возможны ложные дубли — документировать restore procedure).

---

## 11. Тест-матрица идемпотентности (обязательная)

| # | Сценарий | Ожидание |
|---|----------|----------|
| 1 | Push ORDER_CREATE дважды | 1 order |
| 2 | WS ORDER_CREATED дважды | 1 kitchen card |
| 3 | Pull overlapping ranges | нет дублей проекций |
| 4 | ITEM_STATUS READY ×2 | один переход, один event effect |
| 5 | Import same external_id ×2 | DUPLICATE, 1 order |
| 6 | Accrual after COMPLETED ×2 | 1 loyalty tx |
| 7 | Kill app during IN_FLIGHT | retry → no dup |
| 8 | Server restart mid-ack | pull resumes by seq |
| 9 | Two menu edits offline (single device) | порядок outbox, version conflicts handled |
| 10 | Offline create → server down → up | order appears on kitchen once |

---

## 12. Наблюдаемость

Сервер логирует:

- push accept/duplicate/reject counts per device
- pull lag (`server_max_seq - device.last_ack_seq`)
- import duplicate rate

Клиент показывает sync status screen (требование роли оператора в спеке).

---

## 13. Нефункциональные ограничения v1

- 4 устройства, локальная LAN — горизонтальное масштабирование Kafka не требуется.
- Redis — для Channels layer (и опционально очередей), не как source of truth.
- Размер pull batch: 100 events (настраиваемо).
- Payload events держать компактным; крупные справочники — через versioned menu endpoints при `MENU_INVALIDATE`.

---

## 14. Итог: инварианты sync

1. **Local write first** для действий пользователя на устройстве.
2. **Каждая операция имеет UUID**; повтор = no-op side effects.
3. **Заказы синхронизируются событиями**, не full snapshot replace.
4. **Сервер — авторитет** для баланса бонусов, номеров заказов, финальных статусов.
5. **Кухня видит заказ только после server accept** (consistency over false local cross-device optimism).
6. **WS ускоряет, Event Log восстанавливает.**
