# Offline-First Synchronization Architecture (этап 6.1)

**Статус:** design only (код не менялся)  
**Базовый HEAD:** `df7c883f7c0d83005ddbed4dfee8cd6ffb74b1e1`  
**Связанные документы:** `PROJECT_SPEC.md`, `docs/SYNC.md`, `docs/API.md`, `docs/ORDER_PROCESSING.md`, `docs/ARCHITECTURE.md`  
**Важно:** этот документ проектирует целевую архитектуру поверх **фактически реализованного** кода. Где `SYNC.md` / `PROJECT_SPEC` расходятся с кодом, приоритет у кода; расхождения зафиксированы в §12.

---

## 1. Текущее состояние (as-is)

### 1.1. Backend (реализовано)

| Область | Факт |
|---------|------|
| Создание заказа | `POST /api/v1/orders/` — `id` + `operation_id` + `create_request_hash`; `source=INTERNAL_OPERATOR` выставляет сервер; цены считает `PricingService`; snapshot mismatch → `PRICE_CONFLICT`; версия меню → `MENU_VERSION_STALE` |
| Оплата | `POST /api/v1/orders/{id}/confirm-payment/` — отдельный `operation_id` / `payment_request_hash`; `payment_confirmation_source=OPERATOR_MANUAL`; заказ создаётся **UNPAID** |
| Кухня | `GET/POST .../kitchen/...`; переходы `NEW→PREPARING/CANCELLED`, `PREPARING→READY/CANCELLED`; `KitchenStatusIdempotencyReceipt` |
| WebSocket | Только кухня: `ws/v1/kitchen/`; notify-only; REST — источник истины |
| Sync API | **Не реализован.** `apps.sync` — пустой stub; таблиц `sync_operations` / `server_events` нет |

### 1.2. Android (реализовано)

| Область | Факт |
|---------|------|
| Room | Только `registered_device` (метаданные pairing). Device Token / JWT — **не** в Room |
| Operator | `OperatorSession` — in-memory cart + frozen create/payment payloads |
| Kitchen | `KitchenPendingOps` — in-memory; reconcile только для `unknownResult`; без optimistic update |
| WorkManager | Heartbeat + Outbox `SyncWorker` (этап 6.7) |
| Repos | Menu / Order / Kitchen — network-only |

**Вывод этапа 6.1:** offline-first потребует нового локального слоя и (на следующих этапах) согласованных sync-контрактов. Существующие REST-эндпоинты с per-operation idempotency — фундамент; их нельзя ломать.

---

## 2. Цели и принципы

1. **Write-local-first** для допустимых offline-действий: UI пишет в Room → Outbox → (когда сеть есть) push.
2. **Server authority** для денег, `payment_status`, `cooking_status`, агрегатов заказа.
3. **Stable identity:** клиентские UUID (`order.id`, `item.id`, `operation_id`) назначаются **до** первой попытки сети и не меняются при retry.
4. **Identical retry:** при `UNKNOWN_RESULT` повтор — тот же `operation_id` + тот же payload hash.
5. **No silent price mutation:** при `PRICE_CONFLICT` / `MENU_VERSION_STALE` заказ остаётся локально pending до решения оператора.
6. **Payment is never implied by create:** offline create ≠ paid; confirm-payment — отдельная операция с аудитом.
7. **WebSocket = accelerator only;** REST snapshot / pull — источник истины.
8. **Не в scope 6.x MVP:** Kiosk, внешняя БД, offline redeem бонусов, P2P между планшетами без сервера, полноценный фоновый sync «всегда».

```mermaid
flowchart LR
  UI[Compose UI] --> Repo[Repository]
  Repo --> Room[(Room SQLite)]
  Repo --> Outbox[Outbox table]
  Sync[SyncEngine] --> Outbox
  Sync --> REST[Existing REST APIs]
  WS[Kitchen WS] -.->|notify| Sync
  Sync --> Room
```

---

## 3. Компоненты (to-be)

```mermaid
flowchart TB
  subgraph Android
    UI[Operator / Kitchen UI]
    Repo[Domain Repositories]
    Room[(Room)]
    Outbox[(outbox_operations)]
    SyncEng[SyncEngine]
    WM[WorkManager: SyncWorker + Heartbeat]
    Net[Retrofit + OkHttp]
  end
  subgraph Server
    REST[DRF endpoints]
    OPS[OrderProcessingService / PaymentConfirmation / KitchenStatus]
    PG[(PostgreSQL)]
    CH[Channels kitchen WS]
  end
  UI --> Repo
  Repo --> Room
  Repo --> Outbox
  SyncEng --> Outbox
  SyncEng --> Net
  WM --> SyncEng
  Net --> REST
  REST --> OPS --> PG
  CH -.->|kitchen.notify| SyncEng
```

| Компонент | Ответственность |
|-----------|-----------------|
| **Room** | Единственное долговременное UI/state хранилище на устройстве |
| **Repository** | Единая точка мутаций: пишет Room + Outbox; не вызывает «тихие» API из UI |
| **SyncEngine** | Отправитель outbox через process-wide mutex + atomic claim; backoff; reconcile UNKNOWN; pull/catch-up |
| **WorkManager SyncWorker** | Периодический/триггерный flush при Connectivity + после boot; тот же process + mutex; **не** отдельный process |
| **Kitchen WS client** | Уже есть: событие → REST refresh / enqueue pull (не мутации) |

---

## 4. Локальное хранение (Room)

### 4.1. Классификация данных

| Класс | Примеры | Источник истины |
|-------|---------|-----------------|
| **A. Cached server data** | Меню, категории, продукты, station metadata | Сервер (versioned upsert) |
| **B. Local drafts** | Корзина / черновик заказа до «Создать» | Клиент (можно отменить локально) |
| **C. Outbox operations** | ORDER_CREATE, CONFIRM_PAYMENT, ITEM_STATUS | Клиент до ACK; сервер после |
| **D. Confirmed server mirror** | OrderSummary, KitchenItem после 2xx / idempotent replay | Сервер |
| **E. Sync metadata** | last_success_at, cursors, pending counts | Клиент |

### 4.2. Предлагаемые сущности (design; миграции — этап 6.2+)

```text
menu_category_cache
menu_product_cache
device_settings_cache          -- mirror RegisteredDevice (+ sync flags)
local_order                   -- draft / pending / synced mirror
local_order_item              -- snapshots: name, unit_price_kopecks, station, menu_version, qty
outbox_operation              -- durable queue (см. §5)
sync_state                    -- singleton/device row: last_push_at, last_pull_at, flags
kitchen_task_cache            -- station board mirror by KitchenTask UUID (Room v4+; was kitchen_item_cache)
kitchen_pending_durable       -- optional mirror of KitchenPendingOps for crash safety (superseded by Outbox)
```

#### 4.2.1. `local_order` (ключевые поля)

| Поле | Назначение |
|------|------------|
| `local_id` / `order_uuid` | Клиентский UUID = будущий `orders.id` |
| `server_number` | Nullable до успешного create |
| `sync_status` | `DRAFT` / `PENDING_SYNC` / `SYNCED` / `CONFLICT` / `FAILED_FINAL` |
| `payment_status` | Локальное отражение; authoritative после сервера |
| `preview_total_kopecks` | Предварительная сумма клиента |
| `server_total_kopecks` | После ответа сервера |
| `menu_version` | Order-level snapshot |
| `client_created_at` | Frozen at first create intent |
| `create_operation_id` | Frozen UUID |
| `create_payload_hash` | Для детекта локальной порчи payload |

#### 4.2.2. `local_order_item`

| Поле | Назначение |
|------|------------|
| `item_uuid` | Клиентский id позиции |
| `product_id` | Catalog id |
| `product_name_snapshot` | Frozen |
| `unit_price_kopecks` | Frozen (Long, never Float) |
| `kitchen_station_code` | Frozen |
| `menu_version` | Product version at draft time |
| `quantity` | |
| `comment` | |

#### 4.2.3. Что **не** хранить в Room

- Device Token / JWT plaintext или ciphertext (остаются Secure* + DataStore)
- «Авторитетные» цены без snapshot (только кэш меню + frozen snapshots заказа)

---

## 5. Outbox

### 5.1. Модель `outbox_operation`

| Поле | Тип / смысл |
|------|-------------|
| `operation_id` | UUID, PK логический; immutable |
| `device_id` | UUID устройства |
| `operation_type` | enum (ниже) |
| `entity_id` | order UUID / item UUID |
| `payload` | JSON (точный REST body) |
| `payload_hash` | SHA-256 нормализованного payload (как на сервере, где применимо) |
| `created_at` | client clock |
| `retry_count` | int |
| `next_retry_at` | nullable |
| `status` | lifecycle (ниже) |
| `last_error` | code + message |
| `server_result` | JSON cached success body (для offline UI после ACK) |
| `depends_on_operation_id` | nullable — ordering (payment after create) |
| `claimed_at` | nullable Instant; момент успешного claim |
| `claimed_by` | nullable string; id worker/executor (SyncWorker UUID / process tag) |
| `lease_until` | nullable Instant; до этого момента другой executor не может claim |

### 5.2. Типы операций (MVP sync)

| Type | REST | Offline enqueue? |
|------|------|------------------|
| `ORDER_CREATE` | `POST /api/v1/orders/` | **Да** |
| `ORDER_CONFIRM_PAYMENT` | `POST .../confirm-payment/` | **Да, только если** заказ уже `SYNCED` (есть серверный id) **и** оператор явно подтвердил оплату |
| `KITCHEN_ITEM_STATUS` | `POST .../kitchen/items/{id}/status/` | **Условно** (см. §7) |
| Menu mutate | — | **Нет** (Admin only) |
| Loyalty redeem | — | **Нет** (запрещено offline) |

### 5.3. Жизненный цикл

```mermaid
stateDiagram-v2
  [*] --> PENDING: local commit
  PENDING --> IN_PROGRESS: atomic claim
  RETRY_WAIT --> IN_PROGRESS: atomic claim after backoff
  UNKNOWN_RESULT --> IN_PROGRESS: atomic claim identical retry
  IN_PROGRESS --> CONFIRMED: HTTP 2xx or idempotent replay
  IN_PROGRESS --> RETRY_WAIT: Network / Timeout / 5xx (lease cleared under mutex)
  IN_PROGRESS --> UNKNOWN_RESULT: process death then lease recovery under mutex*
  UNKNOWN_RESULT --> CONFIRMED: reconcile sees server applied
  IN_PROGRESS --> CONFLICT: IDEMPOTENCY_CONFLICT / PRICE_CONFLICT / MENU_VERSION_STALE / ORDER_STATE_ERROR**
  CONFLICT --> FAILED_FINAL: operator abandons / unrecoverable
  CONFLICT --> PENDING: operator resolves (e.g. refresh menu, new create op)
  CONFIRMED --> [*]
```

\* Переход `IN_PROGRESS` → `UNKNOWN_RESULT` при recovery **только** под process-wide mutex (§5.4.2) и только когда нет активного HTTP владельца в этом процессе. Истечение `lease_until` **само по себе** не доказывает, что предыдущий HTTP завершился. Recovery **не** меняет `operation_id` и `payload`.  
\*\* `ORDER_STATE_ERROR` для кухни: не auto-retry с тем же target, если сервер уже в другом состоянии — reconcile + UI.

### 5.4. Атомарный claim, process-wide mutex и конкурентные исполнители

На одном устройстве могут одновременно жить несколько точек входа: foreground `SyncEngine`, `WorkManager SyncWorker`, reconnect-triggered flush, manual sync — все в **одном** Android-процессе. Под process-wide mutex в сеть уходит **не больше одной** outbox HTTP-отправки за раз (последовательно, включая «независимые» ops). Параллельные HTTP одной строки или двух разных строк внутри процесса **запрещены** в MVP. Это обеспечивается mutex + atomic claim (§5.4.6); lease alone **недостаточен**.

#### 5.4.1. Условный claim в Room transaction

Claim — единственный путь `PENDING` / `RETRY_WAIT` / `UNKNOWN_RESULT` → `IN_PROGRESS`. Выполняется **только** под владением process-wide mutex (§5.4.2):

```text
BEGIN TRANSACTION;
  UPDATE outbox_operation
  SET status = 'IN_PROGRESS',
      claimed_at = :now,
      claimed_by = :executor_id,
      lease_until = :now + :lease_duration,
      last_error = NULL
  WHERE operation_id = :id
    AND status IN ('PENDING', 'RETRY_WAIT', 'UNKNOWN_RESULT')
    AND (next_retry_at IS NULL OR next_retry_at <= :now)
    AND dependency_satisfied(:depends_on_operation_id);
  -- dependency_satisfied: depends_on IS NULL OR depends_on.status = CONFIRMED
COMMIT;
```

- Успех: `rowsAffected == 1` → executor владеет claim; далее HTTP **под тем же mutex**.
- Неудача: `rowsAffected == 0` → **второй исполнитель пропускает** эту операцию (уже claimed / не готов / зависимость не закрыта) и берёт следующую кандидатку.

**Гарантия atomic claim:** два executor'а не могут одновременно получить одну outbox-строку (`rowsAffected` максимум 1). Это **не** заменяет mutex на время HTTP.

#### 5.4.2. Process-wide mutex (обязательный)

Все точки входа в синхронизацию используют **один** process-wide mutex (например Kotlin `Mutex` / single-thread sync dispatcher / exclusive `SyncGate`).

**MVP-модель отправки:** mutex удерживается от claim до завершения HTTP и persist в Room → **все** outbox-операции одного Android-процесса уходят в сеть **последовательно**. Независимые операции внутри одного процесса **не** отправляются параллельно. Параллельность — только между **разными физическими устройствами** (у каждого свой процесс, свой SyncEngine, свой локальный mutex; сервер принимает их одновременно).

| Правило | Смысл |
|---------|--------|
| Единый lock | SyncEngine, WorkManager SyncWorker, foreground flush, reconnect flush, manual sync — **один** механизм |
| Один Android-процесс | Все MVP entry points работают в **одном** process приложения; WorkManager **не** должен запускать SyncWorker в отдельном процессе |
| Обход запрещён | Прямой push outbox в обход mutex **запрещён** |
| Hold across HTTP | От claim до конца HTTP + Room persist mutex **не** освобождается |
| Sequential send | Внутри процесса в сети одновременно не больше одной outbox HTTP-отправки |
| Release after persist | После фиксации результата в Room mutex отпускается; затем можно claim следующей op |
| Process death | Mutex освобождается ОС; после нового запуска разрешён recovery просроченных `IN_PROGRESS` |
| Не inter-process | Обычный in-process Kotlin `Mutex` **не** защищает от другого Android-процесса; при появлении multi-process компонентов понадобится IPC-lock / иная координация |

```mermaid
flowchart TD
  A[Sync entry: WM / foreground / reconnect / manual] --> B{Acquire process-wide mutex}
  B -->|busy| C[Wait or exit: no parallel send/recovery]
  B -->|acquired| D[Optional: recover stale IN_PROGRESS]
  D --> E[Atomic Room claim next ready op]
  E -->|rows=0| F[Release mutex if queue idle]
  E -->|rows=1| G[HTTP with frozen payload]
  G --> H[Persist outcome in Room]
  H --> I[Release mutex]
  I --> J[Next entry may claim another op]
```

Пока mutex удерживается владельцем с активным HTTP, другой executor **не** может:
- запустить recovery `IN_PROGRESS` → `UNKNOWN_RESULT`;
- claim / отправить **любую** другую outbox-операцию (в т.ч. «независимую»);
- повторно отправить тот же `operation_id`.

**Будущая оптимизация (не MVP):** если понадобится параллельная отправка независимых операций внутри одного устройства — расширить до per-operation locking и отдельной координации recovery. Это **не** входит в MVP и не должно усложнять текущую реализацию.

#### 5.4.3. Lease (диагностика и crash recovery, не sole lock)

| Поле | Правило |
|------|---------|
| `lease_until` | `claimed_at + lease_duration`; **должен быть согласован** с HTTP client timeout (lease ≥ timeout) |
| `claimed_by` | Id владельца claim; диагностика + определение, кто держит/держал операцию |
| Продление | Для долгих запросов — продление lease **под mutex**, пока HTTP ещё идёт |
| Истечение lease | **Не** означает, что предыдущий HTTP завершился; внутри живого процесса recovery по expiry **запрещён** без mutex и при активном send |

**Антипаттерн (запрещён):** «lease истёк → сразу `UNKNOWN_RESULT` → второй executor шлёт тот же `operation_id`», пока первый HTTP ещё может быть in-flight в том же процессе.

#### 5.4.4. Recovery зависших `IN_PROGRESS`

Recovery просроченного `IN_PROGRESS` выполняется **только** при владении process-wide mutex и только когда в этом процессе нет активного HTTP для данной операции (после process death / cold start это всегда так).

| Событие | Действие |
|---------|----------|
| Аварийное завершение процесса | Mutex сброшен ОС; после нового запуска под mutex: `IN_PROGRESS` + `lease_until < now` → `UNKNOWN_RESULT`; очистить `claimed_by` / `lease_until`; **не** трогать `operation_id`, `payload`, `payload_hash` |
| Следующий flush (под mutex) | Claim из `UNKNOWN_RESULT` → identical retry (тот же body) |
| Закрытие приложения mid-request | После cold start: recovery под mutex → `UNKNOWN_RESULT` → identical retry / reconcile |
| Перезагрузка планшета | Room durable; stale `IN_PROGRESS` → `UNKNOWN_RESULT` на старте под mutex; SyncWorker на boot через тот же gate |
| Lease истёк, процесс жив, HTTP ещё идёт | Recovery **не** выполняется; владелец держит mutex; при необходимости продлевает lease |

**Запрещено при recovery:** mint нового `operation_id`, пересборка payload, silent drop операции, recovery в обход mutex.

#### 5.4.5. Поведение второго исполнителя

```mermaid
flowchart TD
  A[Executor B wants flush] --> M{Process-wide mutex free?}
  M -->|no| W[Wait / skip: cannot recover or send]
  M -->|yes acquire| B{Atomic claim UPDATE}
  B -->|rows=1| C[Send REST under mutex]
  B -->|rows=0| D[Skip: already claimed / deps]
  D --> E[Next candidate or release]
  C --> F{HTTP outcome}
  F -->|2xx / idempotent| G[CONFIRMED; clear lease; release mutex]
  F -->|retryable| H[RETRY_WAIT or UNKNOWN_RESULT; clear lease; release mutex]
  F -->|conflict 4xx| I[CONFLICT; clear lease; release mutex]
```

#### 5.4.6. Границы гарантий

| # | Механизм | Что гарантирует | Чего **не** гарантирует |
|---|----------|-----------------|-------------------------|
| 1 | **Atomic Room claim** | Два executor'а не получают одну outbox-строку одновременно (`rowsAffected ≤ 1`) | Что HTTP первого уже закончился, если кто-то смотрит только на `lease_until` |
| 2 | **Process-wide mutex** | Внутри одного Android-процесса все outbox HTTP последовательны; нет recovery, пока идёт send; все entry points через один lock | Защиту после kill процесса; защиту от **другого** Android-процесса (нужен IPC-lock); in-process parallelism независимых ops (не MVP) |
| 3 | **Lease + `claimed_by`** | Crash/boot recovery эвристика; диагностика владельца; согласованность с timeout / продление | Само по себе отсутствие параллельных HTTP при живом процессе |
| 4 | **Server idempotency** | Повтор с тем же `operation_id`+payload не даёт второго бизнес-эффекта | Замену клиентской блокировки; не оправдывает параллельные in-flight запросы |

**Не заявлять:** что одного lease достаточно, чтобы исключить параллельные HTTP.  
**Заявлять:** Room claim + process-wide mutex на клиенте; серверная идемпотентность — последний рубеж, не замена клиентской блокировки.

#### 5.4.7. Согласованность со stateDiagram (§5.3)

Допустимые входы в `IN_PROGRESS`: только через atomic claim (под mutex) из `PENDING` | `RETRY_WAIT` | `UNKNOWN_RESULT`.  
Прямой переход `CONFIRMED` / `CONFLICT` / `FAILED_FINAL` → `IN_PROGRESS` **запрещён**.  
`IN_PROGRESS` → `UNKNOWN_RESULT` при recovery — только под mutex после process death / cold start (не по «голому» lease expiry при живом send).

### 5.5. Поведение при сбоях

| Событие | Поведение |
|---------|-----------|
| Закрытие приложения mid-request | После cold start под mutex: lease recovery → `UNKNOWN_RESULT` → identical retry или reconcile |
| Перезагрузка планшета | Outbox durable; SyncWorker на boot через mutex; stale `IN_PROGRESS` → `UNKNOWN_RESULT` |
| Нет сети | Остаётся `PENDING`/`RETRY_WAIT`; UI показывает pending count |
| Timeout / 5xx | `UNKNOWN_RESULT` или `RETRY_WAIT`; **тот же** operation_id/payload; lease сбрасывается; затем release mutex |
| HTTP 4xx Validation | `CONFLICT`/`FAILED_FINAL` по коду; **не** крутить бесконечно |
| `PRICE_CONFLICT` / `MENU_VERSION_STALE` | `CONFLICT`; заказ локально виден; оператор обновляет меню / подтверждает политику |
| `IDEMPOTENCY_CONFLICT` | `CONFLICT`; **не** генерировать новый UUID автоматически |
| Повтор идентичного запроса | Сервер возвращает cached/idempotent 200 → `CONFIRMED` |
| Payment до create ACK | Запрещено: dependency edge `CONFIRM_PAYMENT.depends_on = ORDER_CREATE` |
| Два worker на одну op (живой процесс) | Второй ждёт/пропускает mutex; claim `rowsAffected=0` если уже claimed |
| Lease истёк при живом HTTP | Recovery **не** запускается; mutex удерживается отправителем |

### 5.6. Совместимость с текущей идемпотентностью

| Серверный механизм | Клиентский outbox |
|--------------------|-------------------|
| `orders.id` + `create_operation_id` + hash | `ORDER_CREATE.operation_id` = create_operation_id; payload frozen incl. `client_created_at` |
| `payment_operation_id` + hash | Отдельная строка outbox; `paid_at` frozen once |
| `KitchenStatusIdempotencyReceipt` | `KITCHEN_ITEM_STATUS.operation_id`; baseline/target как в `KitchenPendingOps` |

**Правило:** outbox **не** вводит второй слой id. Он хранит те же UUID, что уже шлёт online-клиент.

---

## 6. Синхронизация заказов (Operator)

### 6.1. Offline create flow

```mermaid
sequenceDiagram
  participant Op as Operator UI
  participant Repo as OrderRepository
  participant Room as Room
  participant OB as Outbox
  participant Sync as SyncEngine
  participant API as POST /orders/

  Op->>Repo: Confirm create (cart frozen)
  Repo->>Room: insert local_order + items (PENDING_SYNC, UNPAID)
  Repo->>OB: ORDER_CREATE (PENDING, frozen payload)
  Repo-->>Op: Show "ожидает синхронизации" + local id
  Sync->>OB: claim IN_PROGRESS
  Sync->>API: identical body
  alt 201/200 idempotent
    API-->>Sync: Order DTO (number, totals)
    Sync->>Room: SYNCED, server_number, server_total
    Sync->>OB: CONFIRMED + server_result
  else PRICE_CONFLICT / MENU_VERSION_STALE
    API-->>Sync: 409
    Sync->>OB: CONFLICT
    Sync->>Room: sync_status=CONFLICT
    Op->>Op: Show both prices / refresh menu
  else Network/5xx
    Sync->>OB: UNKNOWN_RESULT / RETRY_WAIT
  end
```

### 6.2. Цены и конфликты

1. Локально сохраняется **client snapshot** (копейки `Long`).
2. Сервер **пересчитывает** из каталога; клиентская цена не авторитетна.
3. Если snapshot ≠ catalog → сервер **отклоняет** (`PRICE_CONFLICT` / `MENU_VERSION_STALE`) — **молчаливой подмены цены нет** (текущее поведение `OrderProcessingService`).
4. UI обязан показать расхождение; варианты (продуктовые, реализация позже):
   - обновить кэш меню и создать **новую** операцию (новые UUID) с актуальными snapshots;
   - или (будущая политика) явный confirm «принять серверную цену» отдельным payload — **не** silently.
5. Idempotent retry уже accepted заказа → вернуть существующий без пересчёта.

### 6.3. Оплата offline

- Create offline **не** выставляет `PAID`.
- `ORDER_CONFIRM_PAYMENT` в outbox только после:
  - create `CONFIRMED`/`SYNCED`;
  - явного чекбокса оператора («заказ уже оплачен»);
  - frozen `payment_method` / `payment_reference` / `paid_at` / `payment_operation_id`.
- Аудит остаётся серверным (`AuditLog PAYMENT_CONFIRMED`, `OPERATOR_MANUAL`).
- Пока create не synced — UI: «сначала дождитесь синхронизации заказа».

### 6.4. Отображение

| Состояние | UI |
|-----------|-----|
| `PENDING_SYNC` | Бейдж «ожидает сервер»; нет серверного номера |
| `SYNCED` | Номер заказа, server total (если ≠ preview — показать оба) |
| `CONFLICT` | Блокировка оплаты; действия разрешения |
| `UNKNOWN_RESULT` на create | «Результат неизвестен — безопасный повтор» |

---

## 7. Синхронизация кухни (HOT / COLD / GRILL)

### 7.1. As-is правила, которые сохраняем

- Нет optimistic update.
- Один pending op на `itemId`.
- `unknownResult` → identical retry; другой target заблокирован.
- `idempotencyConflict` → не mint новый UUID.
- Reconcile **только** после `unknownResult` (in-flight snapshot не чистит pending).
- Станция только с устройства сервера.

### 7.2. Что класть в durable queue

| Действие | В outbox offline? | Почему |
|----------|-------------------|--------|
| `NEW→PREPARING`, `PREPARING→READY`, `*→CANCELLED` | **Да (с оговорками)** | Уже идемпотентны на сервере; нужно переживать reboot |
| Мутация «чужой» станции | Нет | Сервер 404 |
| Accept статуса без REST confirm | Нет | Запрещён optimistic UI |

**Оговорка:** даже при durable outbox перед отображением READY/PREPARING UI ждёт серверного confirm (как сейчас). Локальная очередь ≠ локальный показ целевого статуса.

### 7.3. Конфликты при восстановлении связи

```mermaid
flowchart TD
  A[Local pending ITEM_STATUS] --> B{Push}
  B -->|200 same/hash| C[CONFIRMED + refresh board]
  B -->|ORDER_STATE_ERROR| D[Refresh item]
  D --> E{Server status}
  E -->|== target| C
  E -->|== baseline| F[Keep op / operator retry]
  E -->|other| G[CONFLICT UI: do not overwrite server]
  B -->|IDEMPOTENCY_CONFLICT| H[Freeze op; investigation]
  B -->|5xx/Network| I[UNKNOWN_RESULT; same op_id]
```

**Нельзя:** молча перезаписать серверный статус локальным желаемым.  
**Нельзя:** потерять `operation_id` после UNKNOWN.

### 7.4. Board cache

- `kitchen_item_cache` обновляется из REST list/detail.
- WS `items.created` / `status_changed` → enqueue REST refresh (уже так).
- Dedup по `item.id`.
- При offline: показывать **последний успешный** cache + явный баннер offline; новые серверные заказы не появятся до reconnect (нет P2P).

---

## 8. Протокол синхронизации

### 8.1. Кто инициирует

| Триггер | Действие |
|---------|----------|
| User action | Local write + outbox insert |
| Connectivity restored | SyncEngine.flush() |
| App foreground / boot | flush + pull |
| WorkManager periodic | flush (и позже pull), отдельно от heartbeat |
| Kitchen WS event | pull/refresh kitchen (не замена outbox) |
| Manual «Синхронизировать» | flush + pull |

### 8.2. Порядок отправки и зависимости

1. **Топология:** операция с `depends_on_operation_id` claim-ится только если зависимость в `CONFIRMED`.
2. **`ORDER_CONFIRM_PAYMENT` не отправляется** до `ORDER_CREATE` → `CONFIRMED` (dependency edge обязательна).
3. **Один заказ — последовательно:** outbox-ops с одним `entity_id` = order UUID — по цепочке зависимостей / `created_at` (create → payment).
4. **Внутри одного Android-процесса — всё последовательно (MVP):** один process-wide mutex (§5.4.2); claim → HTTP → Room persist → release; независимые заказы / kitchen items **не** уходят в сеть параллельно на одном устройстве — только друг за другом (очередь ready-ops).
5. **Одна операция — один отправитель:** mutex + atomic claim; два entry points **не** шлют один `operation_id` параллельно и не шлют две разные ops параллельно в одном процессе.
6. **Между устройствами — параллельно:** operator-планшет и kitchen-планшеты (HOT/COLD/GRILL) синхронизируются одновременно каждый со своим SyncEngine/mutex; сервер — точка сходимости.
7. На одном device порядок ready-ops: зависимости, затем FIFO / `created_at`.

```mermaid
flowchart TB
  subgraph DeviceA [Operator tablet — sequential under one mutex]
    C1[ORDER_CREATE A] --> P1[CONFIRM_PAYMENT A]
    P1 --> C2[ORDER_CREATE B]
  end
  subgraph DeviceB [Kitchen HOT — own process mutex]
    K1[ITEM_STATUS i1] --> K2[ITEM_STATUS i2]
  end
  DeviceA -.->|concurrent via server| S[(Django REST)]
  DeviceB -.->|concurrent via server| S
```

### 8.3. Batch vs single

**MVP recommendation:** одиночные REST-вызовы существующих endpoints (уже идемпотентны).  
Batch `/sync/push` — **будущий** контракт (`docs/SYNC.md`); не внедрять на 6.1; при появлении — обёртка над теми же domain services.

### 8.4. Pull / catch-up

**Сейчас:** kitchen pull = `GET /kitchen/orders/` (+ status filters); operator orders list существует, но не используется как event log.  
**Целевое (после backend sync stage):** `server_events` + cursor `after_seq` как в `SYNC.md`.  
**До появления event log:** SyncEngine делает REST snapshots (`GET /api/v1/menu/categories/` + `GET /api/v1/menu/products/` и/или `GET /api/v1/menu/`, kitchen board, order by id).

### 8.5. Несколько планшетов

| Сценарий | Правило |
|----------|---------|
| 1 OPERATOR + 3 KITCHEN | Server fan-out; kitchen видит только свою станцию |
| 2 OPERATOR (будущее) | Разные `operation_id` / `order.id`; сервер — арбитр |
| Offline A, online B | Нет обмена заказами без сервера |
| Одновременный status change | Unique receipt / state machine; loser → `ORDER_STATE_ERROR` → refresh |

### 8.6. Частичная синхронизация

- Create OK, payment fail → заказ SYNCED/UNPAID; payment op RETRY/UNKNOWN.
- Create UNKNOWN, later reconcile finds order → mark CONFIRMED without second create payload change.
- Crash after server success before local ACK → identical retry returns existing → CONFIRMED.

---

## 9. API-контракты (использование / будущие)

### 9.1. Использовать как есть (не менять на 6.1)

Проверено по `backend/apps/*/urls.py` и `config/routing.py` (не выдуманные paths):

**Orders** (`apps/orders/urls.py`):
- `POST /api/v1/orders/`
- `GET /api/v1/orders/{order_id}/`
- `POST /api/v1/orders/{order_id}/cancel/`
- `POST /api/v1/orders/{order_id}/confirm-payment/`

**Kitchen** (`apps/kitchen/urls.py`):
- `GET /api/v1/kitchen/orders/`
- `GET /api/v1/kitchen/items/{item_id}/`
- `POST /api/v1/kitchen/items/{item_id}/status/`

**Menu** (`apps/menu/urls.py`) — для локального кэша SyncEngine:
- `GET /api/v1/menu/categories/`
- `GET /api/v1/menu/products/`
- `GET /api/v1/menu/` — snapshot (categories + nested products); **существует** в backend и сейчас используется Android `VkysnoApi`
- `GET /api/v1/menu/stations/`

**Devices / Auth** (уже в Foundation; sync не меняет):
- `POST /api/v1/devices/pair/`, `POST /api/v1/devices/heartbeat/`, …
- `POST /api/v1/auth/login/`, `POST /api/v1/auth/refresh/`, …

**WebSocket** (`apps/kitchen/realtime/routing.py`):
- `ws/v1/kitchen/`

Рекомендация для Room menu cache: заполнять из `categories/` + `products/` (явное разделение сущностей §4.2) либо атомарно из snapshot `GET /api/v1/menu/`; оба варианта опираются на существующие endpoints.

### 9.2. Будущие (из `SYNC.md`, не реализовывать здесь)

- `POST /api/v1/sync/push/`
- `GET /api/v1/sync/pull/?after_seq=`
- `POST /api/v1/sync/ack/`
- `ws/sync/` (optional accelerator)

Пока их нет, SyncEngine эмулирует push через §9.1.

### 9.3. Сообщения ошибок (клиентская классификация)

Уже отражено в Android classifiers:

| Код | Create | Payment | Kitchen |
|-----|--------|---------|---------|
| Network/Timeout/5xx | UNKNOWN | UNKNOWN | UNKNOWN |
| VALIDATION / BONUS_REDEEM | FINAL | FINAL | FINAL |
| PRICE_CONFLICT / MENU_VERSION_STALE | CONFLICT (final for this op) | — | — |
| IDEMPOTENCY_CONFLICT | keep / investigate | keep | keep |
| ORDER_STATE_ERROR | — | FINAL-ish | refresh + clear or conflict |

---

## 10. Сценарии ошибок (сводка)

1. **Offline create → reconnect → success:** номер появляется; кухня получает items via WS/REST.  
2. **Offline create → PRICE_CONFLICT:** заказ локально CONFLICT; меню refresh; новый create только с новыми UUID.  
3. **Create UNKNOWN → reboot → retry same op:** server returns existing or creates once.  
4. **Payment before sync:** blocked by dependency.  
5. **Kitchen UNKNOWN + WS snapshot mid-flight:** in-flight not cleared; after markUnknown reconcile may clear if target reached.  
6. **Two stations same item:** impossible (station scoped).  
7. **Token revoked mid-sync:** Unauthorized → stop push; UI re-pair; outbox preserved encrypted locally.

---

## 11. План последующих этапов реализации

| Этап | Содержание | Статус |
|------|------------|--------|
| **6.2** | Room schema: menu cache, local_order/items, outbox, sync_state; migrations; DAO | **Сделано** |
| **6.3** | SyncEngine: outbox push (mutex, claim, recovery, backoff) | **Сделано** (см. §15) |
| **6.4** | Operator write-local create + enqueue Outbox; conflict UI | **Сделано** (см. §16) |
| **6.5** | Durable payment outbox after synced create; audit-preserving confirm | **Сделано** (см. §17) |
| **6.6** | Durable kitchen pending/outbox; migrate KitchenPendingOps → Room | **Сделано** (см. §18) |
| **6.7** | WorkManager SyncWorker; connectivity/boot triggers; pairing diagnostics | **Сделано** (см. §19; hotfix 6.7.1 — lease follow-up + recursive redact) |
| **6.8** | (Backend, отдельный этап) sync push/pull/ack + server_events при необходимости | Далее |

---

## 15. Реализация SyncEngine (этап 6.3)

**Код:** `ru.vkysno.app.core.sync.SyncEngine` (+ `OutboxHttpSender`, `OutboxErrorClassifier`, `SyncBackoff`).  
**DI:** Hilt `@Singleton`; `SyncClock` → `SystemSyncClock` в `DatabaseModule`.  
**Вызов:** `syncEngine.flush()` из UseCase (foreground) и из `SyncWorker` (WorkManager); общий process-wide Mutex.

### Что сделано
- Process-wide `Mutex`; hold от claim до HTTP + Room persist.
- Последовательная отправка всех ops в одном процессе.
- Atomic `OutboxDao.tryClaim()`; payload / operationId / payloadHash immutable.
- **Атомарный persist:** `database.withTransaction` обновляет Outbox + LocalOrder mirror вместе; при отсутствии LocalOrder — rollback и `UNKNOWN_RESULT` (`LOCAL_MIRROR_MISSING`).
- **Cancellation:** `CancellationException` → persist `UNKNOWN_RESULT` в `withContext(NonCancellable)`, затем rethrow; persist после HTTP тоже под `NonCancellable`.
- **Payload integrity:** перед HTTP `payload.operation_id` должен совпадать с Outbox `operationId`, иначе `FAILED_FINAL` без сети.
- Recovery stale `IN_PROGRESS` (lease expired) один раз на процесс под mutex → `UNKNOWN_RESULT`.
- Push через существующий `VkysnoApi` (create / confirm-payment / kitchen status).
- Классификация: 2xx→CONFIRMED; timeout/network→UNKNOWN_RESULT; 5xx/429→RETRY_WAIT; 401/403→stop flush + RETRY_WAIT; PRICE/MENU/IDEMPOTENCY→CONFLICT (+ LocalOrder CONFLICT); kitchen ORDER_STATE_ERROR→CONFLICT.
- Backoff: 2s×2^(n-1), cap 5 мин; `Retry-After` для 429.
- Lease = 60s (≥ OkHttp 10+15s timeouts).

### Что ещё не сделано (после 6.7)
- Menu/kitchen pull в SyncEngine / batch push-pull (6.8+).
- Удаление ручного `flush()` из UseCase (пока сосуществует с Worker).

---

## 16. Offline Operator create (этап 6.4)

**Код:** `OperatorCreateOrderUseCase` / `OperatorCreateOrderUseCaseImpl`, `CreateOrderPayloadFactory`, `OutboxPayloadHasher`.  
**UI:** `PaymentViewModel.createOrder()` → единый локальный путь (не прямой `OrderRepository.createOrder`).

### Поток
1. `OperatorSession.beginCheckoutIfNeeded()` — freeze cart + UUID order/operation + `client_created_at`.
2. Одна Room-транзакция: `LocalOrder` (`PENDING_SYNC`, `UNPAID`) + items (snapshots) + Outbox `ORDER_CREATE` (`PENDING`).
3. Payload = точный JSON `CreateOrderRequestDto`; `payloadHash` = SHA-256(UTF-8 payload) один раз при enqueue.
4. `SyncEngine.flush()`; UI: awaiting sync / SYNCED номер / CONFLICT без silent price change.

### Инварианты (усилены в 6.5)
- Повторный tap не mint-ит новые UUID (idempotent enqueue по `operationId` / `orderUuid`).
- Повторный enqueue внутри Room-транзакции сверяет order/outbox ids, тип, entityId, payloadHash и `payload.operation_id`/`id`.
- Несоответствие / частичное состояние → controlled conflict, без новой операции и без HTTP.
- SyncEngine отклоняет `PAYLOAD_HASH_MISMATCH` / `PAYLOAD_OPERATION_ID_MISMATCH` без HTTP.
- Create ≠ paid.
- UI различает `AwaitingSync` и `UnknownResult` (`RecoveryUiKind.AwaitingSync` vs `UnknownOutcome`).

---

## 17. Durable Payment Outbox + recovery (этап 6.5)

**Код:** `OperatorConfirmPaymentUseCase` / `OperatorConfirmPaymentUseCaseImpl`, `ConfirmPaymentPayloadFactory`, `OperatorSessionRestorer`.  
**UI:** `PaymentViewModel.confirmPayment()` → Outbox `ORDER_CONFIRM_PAYMENT` (не прямой `OrderRepository.confirmPayment`).

### Payment поток
1. Только после `LocalOrder.SYNCED` + явный checkbox оператора.
2. Freeze `payment_operation_id` / `paid_at` / method / reference в `OperatorSession`.
3. Одна Room-транзакция: Outbox `ORDER_CONFIRM_PAYMENT` (`dependsOnOperationId` = create op, `PENDING`); `LocalOrder.paymentStatus` остаётся `UNPAID`.
4. Payload = точный JSON `ConfirmPaymentRequestDto`; `payloadHash` = SHA-256 один раз.
5. `SyncEngine.flush()` → HTTP `/api/v1/orders/{id}/confirm-payment/`; mirror `PAID` только после `CONFIRMED`.
6. `UNKNOWN_RESULT` / conflict: повтор той же записи; новая payment-операция не создаётся, пока активна предыдущая.

### Recovery после перезапуска
- `OperatorSessionRestorer.hydrateIfNeeded()` читает unfinished `LocalOrder` + Outbox.
- Восстанавливает pending create/payment **без** новых UUID.
- После server ack UI показывает серверный номер; оплата разблокируется только при SYNCED.

### Backend (сопутствующее)
- Общий `apps.devices.services.pairing.create_pairing_code` для API и Django Admin.
- Admin показывает plaintext pairing code **один раз** при создании; в БД только SHA-256 `code_hash`.

### Вне этапа 6.5
- Kitchen Outbox (этап 6.6) — сделано.
- WorkManager auto-flush (этап 6.7) — сделано.
- Новые REST endpoints не добавлялись.

---

## 18. Durable Kitchen Outbox (этап 6.6)

**Тип операции:** существующий `OutboxOperationType.KITCHEN_ITEM_STATUS`  
(в ТЗ мог называться `KITCHEN_STATUS_UPDATE` — в коде **не** вводился второй enum; Room хранит `KITCHEN_ITEM_STATUS`).

**Код (этап 6.6):** `KitchenUpdateItemStatusUseCase` / `Impl`, `KitchenStatusPayloadFactory`, `kitchen_item_cache` (Room v3), `KitchenOutboxState`.  
**Актуально с 7.0.1:** кеш = `kitchen_task_cache` (PK=`taskId`), Outbox `targetKind`, см. §20.  
**UI:** `KitchenBoardViewModel.changeStatus(taskId)` → UseCase → Room + Outbox → `SyncEngine.flush()`.

### Поток
1. Задача должна быть в kitchen cache (REST `loadBoard` / `getItem` по `taskId`).
2. Допустимость перехода: от `localDesiredStatus ?: serverStatus` **этой** задачи.
3. Payload = точный JSON `KitchenStatusUpdateRequestDto` (`status`, `operation_id`); hash SHA-256 один раз.
4. Одна транзакция: Outbox `PENDING` + `localDesiredStatus = target`.
5. Цепочка offline: `NEW→PREPARING` затем `PREPARING→READY` → две операции одной задачи, вторая с `dependsOnOperationId`.
6. SyncEngine не шлёт зависимую, пока parent ≠ `CONFIRMED`.
7. Parent `CONFLICT` / `FAILED_FINAL` → dependents → `CONFLICT` (без HTTP).
8. 2xx без совпадения `payload.status` и body.status (и task identity в 7.0.1) → `CONFLICT`.
9. Колонки доски фильтруют по **serverStatus**; desired / sync badge отдельно.

### Recovery
- Outbox + cache переживают reboot; `KitchenOutboxState` восстанавливает pending UI без новых UUID.
- Stale `IN_PROGRESS` → существующий lease recovery SyncEngine.
- REST/WS refresh **сохраняет** `localDesiredStatus`, пока есть unfinished kitchen outbox.

### Backend
- REST контракты не менялись; идемпотентность `KitchenStatusIdempotencyReceipt` уже достаточна.

### Вне этапа 6.6
- WorkManager auto-flush (этап 6.7) — сделано.
- Параллельная отправка независимых ops в одном процессе — по-прежнему запрещена.

---

## 19. WorkManager Auto-Sync + Pairing Diagnostics (этап 6.7)

### Архитектура

```
Outbox enqueue (Room commit)
        ↓
SyncCoordinator.requestSyncAfterEnqueue()
        ↓
SyncScheduler (unique work KEEP / delayed REPLACE)
        ↓
WorkManager (NetworkType.CONNECTED)
        ↓
SyncWorker → SyncEngine.flush()   ← единственный HTTP Outbox path
```

| Компонент | Роль |
|-----------|------|
| **SyncWorker** | `CoroutineWorker` + Hilt; только вызывает `SyncEngine.flush()` |
| **SyncScheduler** | Unique immediate (`vkysno_outbox_sync`, KEEP) + delayed (`vkysno_outbox_sync_delayed`, REPLACE) |
| **SyncCoordinator** | DI facade: после enqueue / на cold start |
| **SyncOutcomeMapper** | `AuthFailure` → `Result.failure()`; `Cancelled` → retry; иначе success |

### Триггеры

1. **После Room commit** Outbox (`ORDER_CREATE`, `ORDER_CONFIRM_PAYMENT`, `KITCHEN_ITEM_STATUS`) → `requestSyncAfterEnqueue()`.
2. **Старт приложения** — `VkysnoApplication.onCreate` + `BootViewModel` reconcile → `ensurePendingSyncOnAppStart()` (только если есть reclaimable ops).
3. **Восстановление сети** — WorkManager constraint `NetworkType.CONNECTED`; задача возобновляется без перезапуска приложения.
4. **Reboot** — штатное восстановление WorkManager persisted work; Room сохраняет `operation_id` / payload / hash / dependsOn / status. Собственный `BootReceiver` **не** добавлялся.

### Сеть (LAN без интернета)

- Constraint: **`NetworkType.CONNECTED`** (любая сеть, включая Wi‑Fi/Ethernet без Internet).
- **Не** используется `UNMETERED` и не требуется validated Internet.
- Локальный сервер в LAN без выхода в Internet — допустимый сценарий синхронизации.

### Backoff, lease recovery и AuthFailure

- Worker не реализует собственный backoff: опирается на Outbox `nextRetryAtEpochMs` / `RETRY_WAIT`.
- После flush `SyncFollowUpPlanner` выбирает ближайшее продолжение:
  - есть ready ops → immediate unique work;
  - иначе `min(earliest nextRetryAt, earliest active leaseUntil)` → delayed work;
  - пустая reclaimable очередь → ничего не планирует.
- **IN_PROGRESS + живой lease** (типичный process death mid-HTTP): `getReadyToSend` / `getEarliestNextRetryAtEpochMs` не видят строку, но `getEarliestActiveLeaseUntilEpochMs` даёт момент wake-up. После expiry следующий flush вызывает `recoverStaleInProgress()` → `UNKNOWN_RESULT` с тем же `operation_id` / payload / hash, затем повторная отправка.
- **Граница времени:** `leaseUntil > now` — активный; `leaseUntil <= now` — stale/recoverable. Active-query использует строгое `>`; recover/`getStaleInProgress` — `<=`, чтобы `leaseUntil == now` не зависал навсегда в `IN_PROGRESS`.
- `SyncEngine.flush()` вызывает `recoverStaleInProgress` **на каждом** проходе под mutex (не только один раз на процесс), чтобы delayed lease wake-up в том же process работал (в т.ч. ровно в момент expiry).
- При одновременных IN_PROGRESS и RETRY_WAIT планируется ближайший timestamp (без busy-loop).
- `SyncResult.StopReason.AuthFailure` (401/403) → `Result.failure()` — **без** бесконечных повторов с теми же credentials.
- `CONFLICT` / `FAILED_FINAL` не входят в reclaimable set — повторно не шлются.
- Ручной `flush()` в UseCase сохранён; сосуществует с Worker через общий Mutex (нет параллельной отправки).

### Pairing diagnostics

**Android** (`PairingDiagnostics`): при неуспехе `POST api/v1/devices/pair/` логирует `PAIRING_FAILED http=… endpoint=… body=…` через `peekBody()` (не ломает `errorBody()` / UI mapping). В debug — безопасное тело с **рекурсивной** redact чувствительных ключей (`device_token`, `access`/`refresh`, `token`, …) на любой глубине Map/List; при ошибке парсинга исходное тело **не** выводится. Сетевые сбои → `logNetworkFailure`; Moshi `JsonDataException` / `JsonEncodingException` → `logSerializationFailure`. Request body и plaintext pairing code **не** логируются.

Пример (debug):

```text
PAIRING_FAILED http=400 endpoint=api/v1/devices/pair/ body={"code":["Invalid or unavailable pairing code."]}
```

**Django** (`apps.devices.pairing` logger): ожидаемые отказы — WARNING `PAIRING_REJECTED stage=… reason=…` (`code_not_found`, `code_expired`, `code_already_used`, `code_revoked`, `device_already_registered`, `serializer_invalid`); неожиданные — ERROR `PAIRING_FAILED` с traceback. HTTP-статусы и клиентские сообщения не менялись; plaintext code / token в логи не попадают.

Пример:

```text
PAIRING_REJECTED stage=code_check reason=code_expired pairing_id=… device_id=…
```

### Вне этапа 6.7
- Backend sync push/pull/ack (6.8).
- Параллельная отправка Outbox.
- Удаление ручного flush из UseCase.

### Stage 7.0 backend note

Backend models per-station work as `KitchenTask`. Kitchen HTTP list/status are task-centric; `POST /kitchen/items/<id>/status/` still resolves `OrderItem` id **scoped to the device station** (legacy Android rows).

---

## 20. Android Multi-Station Kitchen + Offline Outbox (этап 7.0.1)

**Room:** v3 → v4 (`Migrations.MIGRATION_3_4`). No destructive fallback.

### Идентичность

| Поле | Значение |
|------|----------|
| `taskId` | UUID `KitchenTask` — **единственный** id кухонной операции / кеша / Outbox для новых ops |
| `orderItemId` | UUID коммерческой `OrderItem` — может быть общим у HOT и COLD |
| Нельзя | считать `taskId` ↔ `orderItemId` взаимозаменяемыми |

### Room `kitchen_task_cache`

- PK = `taskId`. HOT и COLD одного блюда — две строки.
- Поля: `orderItemId`, `orderId`, `orderNumber`, `productName`, `quantity`, `comment`, `stationCode`, `serverStatus`, `localDesiredStatus`, `createdAt`, `updatedAtEpochMs`, `cachedAtEpochMs`.
- Snapshot одной станции не трогает задачи другой; unfinished Outbox rows не удаляются при исчезновении с REST.

### Миграция v3→v4

1. `DROP kitchen_item_cache` → `CREATE kitchen_task_cache` (кеш **не** переносится: старый `itemId` ≠ новый `taskId`).
2. `ALTER outbox_operation ADD targetKind TEXT NOT NULL DEFAULT 'LEGACY_ITEM'`.
3. Существующие unfinished kitchen ops сохраняют `operation_id` / payload / `payloadHash` / `entityId` (OrderItem UUID) и становятся `LEGACY_ITEM`.

### Outbox `targetKind`

| Значение | `entityId` | HTTP |
|----------|------------|------|
| `KITCHEN_TASK` (новые enqueue) | `taskId` | `POST /api/v1/kitchen/tasks/{taskId}/status/` |
| `LEGACY_ITEM` (миграция / старые ops) | OrderItem UUID | `POST /api/v1/kitchen/items/{id}/status/` |

Выбор endpoint — **только** по `targetKind`, без эвристик по UUID.

### Legacy → Task continuity (7.0.1.1)

`KitchenTaskOutboxLinker` строит единую цепочку для KitchenTask:

1. `KITCHEN_TASK` ops: `entityId == taskId`
2. `LEGACY_ITEM` ops: `entityId == orderItemId` **и** однозначная станция:
   - если `deviceStationCode` задан и ≠ `task.stationCode` → не bind;
   - локально есть задача `(orderItemId, stationCode)`;
   - если в кеше **несколько** KitchenTask на один OrderItem (HOT+COLD) — legacy **не** атрибутируется;
   - на одностанционном kitchen-устройстве REST кеширует только свою станцию → bind однозначен.

Legacy HTTP identity (7.0.1.2 / 7.0.1.3): явный JSON `task_id` обязателен для task-lookup; `id` без `task_id` не считается явным task id. Неизвестный / чужой `task_id` или station mismatch → CONFLICT. Без явного `task_id`: если локальные задачи OrderItem есть, но ни одна не на `kitchen_station_code` ответа → CONFLICT (в т.ч. при HOT+COLD в кеше); пустой кеш → не station mismatch. Fallback `orderItemId+station` только без явного `task_id` и при совпадении станции.

Enqueue новой READY после unfinished legacy PREPARING → `dependsOnOperationId = legacy.operationId`.  
После confirm legacy tip `localDesiredStatus` пересчитывается по **всем** unfinished ops задачи (legacy + task), не по `claimed.entityId` alone.

### Независимые цепочки

- HOT: `HOT_TASK: NEW→PREPARING→READY` и COLD: `COLD_TASK: …` — два `entityId`, два `dependsOn`-графа.
- Нельзя связывать HOT↔COLD через `dependsOn` или общий `entityId`.
- `localDesiredStatus` обновляется только у своей задачи.

### SyncEngine

- Process-wide Mutex + sequential send без изменений.
- Confirm только если body.status совпадает с frozen payload **и**:
  - `KITCHEN_TASK`: `response.id` / `response.task_id` == `entityId`;
  - `LEGACY_ITEM`: `response.order_item_id` (если есть) == `entityId`; локальный кеш мапится через `task_id` / `orderItemId+station` / единственную строку — иначе без фиктивного confirm (mirror missing → `UNKNOWN_RESULT`).
- Lease recovery / WorkManager follow-up без изменений.

### UseCase / UI

- `KitchenUpdateItemStatusUseCase.execute(taskId, …)`.
- Повторный enqueue проверяет identity: `operationId`, `entityId`, `operationType`, `payload`, `payloadHash`, `targetKind=KITCHEN_TASK`.
- UI: одна карточка на задачу; станции/server/local desired видны раздельно; UNKNOWN/AWAITING/CONFLICT не маскируются под confirm.

### Legacy сценарий после обновления приложения

1. v3 устройство: unfinished `KITCHEN_ITEM_STATUS`, `entityId=OrderItem`, payload/hash frozen.
2. Установка 7.0.1 → миграция v4: `targetKind=LEGACY_ITEM`, кеш очищен, Outbox row цел.
3. REST snapshot заполняет `kitchen_task_cache` по `taskId`.
4. SyncEngine шлёт legacy op на `/items/{orderItemId}/status/`; при однозначном map обновляет соответствующую задачу; иначе не подтверждает фиктивно.
5. Новые действия пользователя создают `KITCHEN_TASK` ops на `/tasks/{taskId}/status/`.

### Вне этапа 7.0.1
- Stage 7.1+.
- Удаление legacy endpoint / `LEGACY_ITEM`.
- Параллельный SyncEngine.
- Backend / Django API / оплата / CRUD меню / полный редизайн UI.

---

## 12. Открытые вопросы и расхождения docs ↔ код

| # | Вопрос / расхождение | Рекомендация |
|---|----------------------|--------------|
| 1 | `PROJECT_SPEC` kitchen statuses включают `ACCEPTED`; код — `NEW/PREPARING/READY/CANCELLED` | Проектировать offline по **коду** |
| 2 | `PROJECT_SPEC` order statuses `PARTIALLY_READY` / `COMPLETED`; код cooking `NEW/IN_PROGRESS/READY/CANCELLED` + payment separately | Не смешивать; COMPLETED/выдача — будущий этап |
| 3 | `SYNC.md` предполагает server `sync_operations` уже | Реализовать клиентский outbox сначала на существующих REST; server sync envelope — позже |
| 4 | Нужен ли explicit «accept server price» API? | Открыто; default — reject + refresh menu |
| 5 | Должен ли kitchen status enqueue при offline, если item ещё не в local cache? | Только для items, уже известных устройству (полученных online ранее) |
| 6 | Clock skew `client_created_at` / `paid_at` | Хранить frozen ISO strings; сервер уже парсит |
| 7 | Multi-operator devices | Вне текущего MVP железа; архитектура UUID это допускает |
| 8 | Нужен ли pull menu version watermark отдельным endpoint? | Пока достаточно `GET /api/v1/menu/categories/` + `GET /api/v1/menu/products/` и/или snapshot `GET /api/v1/menu/` |
| 9 | Длительность outbox lease vs HTTP timeout | Lease ≥ client call timeout; продление lease под mutex для долгих запросов; уточнить при 6.6 |

---

## 13. Проверка совместимости (чеклист 6.1)

| Критерий | Оценка |
|----------|--------|
| Совместимость с текущим Android Foundation / Operator / Kitchen | Да: outbox использует те же DTO/UUID |
| Не нарушает серверную идемпотентность | Да: те же operation_id + payload |
| Не меняет серверные цены задним числом | Да: CONFLICT path, no silent accept |
| Не теряет операции при перезапуске | Да: Room outbox (to-be) + mutex-gated lease recovery → UNKNOWN identical retry |
| Одна op не шлётся двумя workers | Да: process-wide mutex + atomic claim (§5.4); lease alone недостаточна |
| Нет in-process parallel send независимых ops (MVP) | Да: sequential under one mutex; parallel только между устройствами |
| Масштаб станций / планшетов | Да: station-scoped kitchen; server fan-out |
| Backend/API не меняются на 6.1 | Да: docs only |

---

## 14. Итог

Этап 6.1 фиксирует **целевую** offline-first архитектуру: Room как локальный источник UI-данных, durable Outbox с жёсткой идемпотентностью, сервер как авторитет денег и статусов, WebSocket как уведомление. Реализация начнётся с 6.2 без ломки существующих REST-контрактов.

## Офлайн-клиенты Android POS (Stage 5.3)

Room 5 добавляет `local_customer` и `local_customer_consent`.
`local_order.customerLocalId` — необязательная ссылка на локальный профиль.
Миграция 4 → 5 сохраняет имеющиеся заказы, Outbox, устройство и кеши.
Создание профиля, запись согласий и вставка `CUSTOMER_REGISTER` атомарны.

`CUSTOMER_REGISTER` хранит замороженное тело `POST /api/v1/customers/sync/`
в формате `gcm1:<iv>:<ciphertext>`. `payloadHash` по-прежнему SHA-256 исходного
HTTP-тела. Перед отправкой SyncEngine восстанавливает те же байты и проверяет
хеш, ID операции и локальный UUID. Другие типы Outbox сохраняют прежний формат.
Отдельный ключ AES-GCM хранится в Android Keystore. Локальный QR также
зашифрован с привязкой к UUID профиля. При диагностике регистрации сохраняются
только машинные коды ошибок. Запись Outbox закреплена за исходным планшетом.

| Состояние клиента | Что происходит |
|---|---|
| `PENDING` | Регистрация ожидает отправки или повтора. Тайм-аут, lease и backoff обслуживает существующий SyncEngine. |
| `MATCH_REQUIRED` | Сервер сохранил ожидающее сопоставление. Outbox фиксирует доставку, сохраняет ID запроса и разблокирует отправку заказа с `customer_local_id`. Клиентский профиль и QR остаются на планшете. |
| `SYNCED` | Серверный UUID и состояние получены. Локальный UUID остаётся прежним. |
| `QR_PENDING` | Канонический UUID известен, но актуальный QR пока не получен или не прошёл проверку. Старый QR не выдаётся для показа. |
| `CONFLICT` / `FAILED` | Операция отклонена. Если сервер ещё не знает локальный ID, зависимый заказ сохраняется с конфликтом. |

`retryMatch` вручную возвращает ту же запись в очередь. Автоматического
опроса ожидающего сопоставления нет. При разрешении Android получает актуальный
QR через POS endpoint по локальному UUID, сверяет серверный UUID и только
потом заменяет шифротекст. Заказы, уже отправленные во время ожидания,
привязывает к каноническому профилю сервер. WorkManager остаётся единым для
заказов, кухни и клиентов. [Контракт клиентского API](CUSTOMERS.md).
