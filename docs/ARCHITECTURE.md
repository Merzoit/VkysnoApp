# Архитектура Restaurant POS

**Версия:** 1.0  
**Основание:** PROJECT_SPEC.md v2.0  
**Статус:** согласовано к реализации после подтверждения плана

---

## 1. Цели архитектуры

Система должна:

1. Работать без интернета (Local-First / Offline-First).
2. Принимать заказы из независимых источников через единый конвейер.
3. Распределять позиции по кухонным направлениям без дублирования.
4. Сохранять целостность заказов (снимки цен, событийная история).
5. Масштабироваться за пределы 4 планшетов без смены бизнес-модели.

---

## 2. Высокоуровневая схема

```text
┌─────────────────────────────────────────────────────────────────┐
│                        ИСТОЧНИКИ ЗАКАЗОВ                         │
│  INTERNAL_OPERATOR │ EXTERNAL_DATABASE │ SELF_SERVICE_KIOSK(*)  │
└──────────────────────────────┬──────────────────────────────────┘
                               │ единый внутренний формат
                               ▼
┌─────────────────────────────────────────────────────────────────┐
│                     MINI PC (локальный сервер)                   │
│  ┌──────────────┐  ┌───────────────────┐  ┌─────────────────┐  │
│  │ Django REST  │  │ OrderProcessing   │  │ Sync Service    │  │
│  │ Framework    │──│ Service           │──│ + Event Log     │  │
│  └──────────────┘  └───────────────────┘  └────────┬────────┘  │
│  ┌──────────────┐  ┌───────────────────┐           │           │
│  │ Django       │  │ PricingService    │           │           │
│  │ Channels WS  │  │ LoyaltyService    │           │           │
│  └──────┬───────┘  └───────────────────┘           │           │
│         │                                           │           │
│  ┌──────▼───────────────────────────────────────────▼───────┐  │
│  │                    PostgreSQL (Central DB)                │  │
│  └──────────────────────────────────────────────────────────┘  │
│  Redis (Channels / optional Celery) · Backup Service            │
└──────────────────────────────┬──────────────────────────────────┘
                               │ LAN Wi‑Fi / Ethernet
          ┌────────────────────┼────────────────────┐
          ▼                    ▼                    ▼
   ┌─────────────┐      ┌─────────────┐      ┌─────────────┐
   │ OPERATOR    │      │ HOT Kitchen │      │ COLD / GRILL│
   │ Android     │      │ Android     │      │ Android     │
   │ Room+SQLite │      │ Room+SQLite │      │ Room+SQLite │
   │ SyncManager │      │ SyncManager │      │ SyncManager │
   └─────────────┘      └─────────────┘      └─────────────┘
```

(*) SELF_SERVICE_KIOSK — задел архитектуры, реализация после первой версии.

---

## 3. Ключевые принципы

### 3.1. Local-First / Offline-First

| Правило | Описание |
|--------|----------|
| Write-local-first | Любое пользовательское действие сначала пишется в Room/SQLite |
| Sync is asynchronous | Сеть — транспорт, не условие работы UI |
| Eventual consistency | Устройства сходятся к состоянию сервера после восстановления связи |
| Server is source of truth | При конфликте авторитет — сервер (с правилами разрешения) |
| Visible sync state | Пользователь видит online/offline и число pending-операций |

### 3.2. Source-Independent Orders

Все источники проходят через `OrderProcessingService`.  
Ни один источник не пишет напрямую в кухонные таблицы и не шлёт события на планшеты в обход сервиса.

### 3.3. Event-Sourced Order Mutations

Состояние заказа меняется только через `order_events` / кухонные статус-события.  
Полная перезапись заказа при каждом статусе запрещена.

### 3.4. Immutable Snapshots

В `order_items` фиксируются название, цена, скидка и кухонное направление на момент создания.  
Последующие правки меню/акций историю не меняют.

### 3.5. Idempotency Everywhere

Каждая клиентская операция и каждое серверное событие имеют UUID.  
Повторная доставка не создаёт дубликатов сущностей, карточек кухни или бонусных начислений.

---

## 4. Backend: модульная структура Django

Соответствует `PROJECT_SPEC.md` §16:

| App | Ответственность |
|-----|-----------------|
| `accounts` | Пользователи, роли, JWT/токены |
| `devices` | Регистрация устройств, heartbeat, права |
| `menu` | Категории, блюда, availability / стоп-лист |
| `kitchen_stations` | Кухонные направления (HOT/COLD/GRILL/…) |
| `promotions` | Акции и правила применения |
| `customers` | Посетители, QR-токены |
| `loyalty` | Бонусные транзакции, настройки лояльности |
| `orders` | Заказы, позиции, события, статусы |
| `order_sources` | Адаптеры внешних источников, import logs |
| `synchronization` | Sync queue server-side, event log, ack, device sync state |
| `audit` | Аудит критических операций |
| `system_settings` | Системные настройки, правила бонусов/скидок |

### 4.1. Доменные сервисы (не View-логика)

```text
OrderProcessingService   — приём, валидация, создание, split по станциям, события
PricingService           — цены, скидки, бонусы к сумме
LoyaltyService           — начисление/списание через транзакции
SyncOrchestrator         — приём push, формирование pull, ack
KitchenDispatchService   — фильтрация событий по station для устройств
DeviceAuthService        — регистрация, токены устройств, RBAC
```

Сервисы вызываются из DRF views / Channels consumers / import adapters.  
Бизнес-логика не живёт в serializers и UI.

---

## 5. Потоки данных

### 5.1. Создание внутреннего заказа (оператор)

```text
UI → ViewModel → Repository → Room (PENDING sync)
                              ↓
                         SyncManager push
                              ↓
                    POST /api/v1/sync/push/  (или POST /orders/)
                              ↓
                    OrderProcessingService (транзакция)
                              ↓
              orders + order_items + order_events + server_events
                              ↓
              Channels → kitchen devices (по station)
                              ↓
              Kitchen SyncManager → Room → UI карточки
```

### 5.2. Внешний импорт

```text
External Adapter → единый DTO → OrderProcessingService
                → unique(source_type, external_id)
                → import_status / mapping
```

### 5.3. Смена статуса кухней

```text
Kitchen UI → локальный order_item status + sync_operation
          → push → сервер валидирует роль/station
          → order_event + пересчёт статуса заказа
          → broadcast OPERATOR + другие заинтересованные устройства
```

---

## 6. Android-архитектура

### 6.1. Слои

```text
┌──────────────────────────────────────────┐
│ Presentation (Compose UI + ViewModels)   │
├──────────────────────────────────────────┤
│ Domain (use cases / pure Kotlin)         │
├──────────────────────────────────────────┤
│ Data                                      │
│  ├── Room DAOs / Entities                 │
│  ├── Repository implementations           │
│  ├── SyncManager + SyncQueue              │
│  ├── Retrofit API                         │
│  └── WebSocket Client                     │
├──────────────────────────────────────────┤
│ Device (settings, camera QR, audio)       │
└──────────────────────────────────────────┘
```

Правила из §18:

- UI не вызывает API напрямую.
- Repository — единственная точка доступа к данным для UI.
- SyncManager — единственный компонент исходящей/входящей синхронизации.
- Все локальные изменения сначала в SQLite.

### 6.2. Варианты сборки / роли

Одно приложение, конфигурация роли при регистрации устройства:

| Device type | Role | UI modules |
|-------------|------|------------|
| `OPERATOR` | operator | orders, menu, promotions, customers, loyalty, sync status |
| `KITCHEN` | kitchen + station | kitchen board, history (только своя станция) |

Роль и `kitchen_station_id` хранятся локально после регистрации и проверяются сервером на каждой защищённой операции.

### 6.3. Структура пакетов Android (предложение)

```text
android/app/src/main/java/.../
├── RestaurantPosApp.kt
├── di/                      # Hilt modules
├── core/
│   ├── network/             # Retrofit, WS, interceptors
│   ├── database/            # Room DB
│   ├── sync/                # SyncManager, queue workers
│   └── ui/                  # theme, common components
├── features/
│   ├── auth/
│   ├── device/
│   ├── menu/
│   ├── orders/
│   ├── kitchen/
│   ├── customers/
│   ├── loyalty/
│   ├── promotions/
│   └── syncstatus/
└── domain/
    ├── model/
    └── usecase/
```

---

## 7. Реальное время и доставка

| Канал | Назначение |
|-------|------------|
| WebSocket (Django Channels) | Мгновенная доставка `server_events` на подключённые устройства |
| HTTP `GET /sync/pull/` | Catch-up после reconnect / missed WS frames |
| HTTP `POST /sync/push/` | Исходящие локальные операции |
| HTTP `POST /sync/ack/` | Подтверждение обработки события устройством |
| Periodic poll | Страховка при «тихом» обрыве WS |

**Инвариант:** WebSocket — ускоритель, не единственный источник истины.  
Журнал `server_events` + `device_sync_state.last_event_seq` гарантируют восстановление.

---

## 8. Безопасность (архитектурный контур)

- JWT (access + refresh) для пользователей; device token привязан к `devices.uuid`.
- RBAC: kitchen не имеет endpoints меню/лояльности/создания заказов (серверная проверка).
- QR содержит только random token, без ПДн.
- Нет хранения банковских данных.
- Audit log для: создание/отмена заказа, изменение меню/цен, бонусные операции, импорт.
- Backup PostgreSQL на отдельный носитель (см. §15 спецификации).

---

## 9. Расширяемость

| Расширение | Как поддерживается |
|------------|-------------------|
| Новые кухонные станции | Запись в `kitchen_stations`, регистрация устройства с station |
| Новые планшеты / кассы | `devices` + `order_sources`, без изменения OrderProcessing |
| Новый источник заказов | Adapter → единый DTO → OrderProcessingService |
| Платежи в будущем | `payment_status` уже отделён от cooking status |

---

## 10. Критерии архитектурного соответствия

Архитектура считается соответствующей спецификации, если:

1. Нет прямого пути «касса → кухня» в обход OrderProcessingService.
2. Нет offline-записи, минующей Room + SyncQueue.
3. Повтор push/pull/WS с тем же UUID не меняет бизнес-состояние повторно.
4. Изменение меню/акции не мутирует исторические order_items.
5. Кухня видит только позиции своей станции.
6. Система работоспособна в сценариях A/B/C из §2.3 спецификации.

Подробности моделей — `DATABASE.md`, API — `API.md`, синхронизация — `SYNC.md`, план — `DEVELOPMENT_PLAN.md`.
