# План разработки Restaurant POS

**Версия:** 1.0  
**Основание:** PROJECT_SPEC.md §17–19 + архитектурные документы  
**Статус:** ожидает подтверждения перед началом реализации

---

## 1. Результат архитектурной подготовки

Созданы документы:

| Документ | Содержание |
|----------|------------|
| `docs/ARCHITECTURE.md` | Общая архитектура, сервисы, Android-слои |
| `docs/DATABASE.md` | Django/Room модели, связи, инварианты |
| `docs/API.md` | Контракты `/api/v1/`, RBAC, DTO |
| `docs/SYNC.md` | Offline-first, outbox, идемпотентность, WS+pull |
| `docs/DEVELOPMENT_PLAN.md` | Этот план |

Реализация приложения **не начата** — только подготовка.

---

## 2. Принципы исполнения этапов

1. Перед этапом — сверка с `PROJECT_SPEC.md` и docs.
2. Не менять согласованную архитектуру без явного решения.
3. Не переходить к следующему этапу без критериев приёмки текущего.
4. Критическая логика (заказы, sync, лояльность) — с тестами.
5. Документировать изменения моделей/API при отклонениях.

---

## 3. Этапы разработки

### Этап 0. Каркас репозитория (короткий, перед Backend)

**Цель:** структура каталогов по §16, tooling, пустые apps.

**Работы:**

- Создать `backend/`, `android/`, `scripts/`, `docker-compose.yml`, `.env.example`, `README.md`
- Django project `config` + apps-заготовки
- Базовый CI-локальный запуск (compose up postgres/redis)

**Приёмка:**

- `docker compose up` поднимает Postgres (+ Redis)
- `manage.py check` проходит

**Оценка:** 0.5–1 день

---

### Этап 1. Backend и инфраструктура

**Цель:** работающий локальный API-скелет с auth и devices.

**Работы:**

- Docker: Django, PostgreSQL, Redis, (опционально nginx)
- Модели: users, roles, devices, device_permissions, system_settings, audit_logs
- JWT auth: login / refresh / logout
- Devices: register, list, heartbeat
- RBAC middleware/permissions
- Базовый health endpoint
- Сиды ролей и 3 kitchen_stations (HOT/COLD/GRILL) — можно в этапе 3, но station model лучше рано

**Приёмка:**

- Логин с планшета/HTTP клиента
- Регистрация 4 устройств с разными ролями/станциями
- Kitchen token не проходит на admin-only endpoint

**Оценка:** 3–5 дней

---

### Этап 2. Android-основа

**Цель:** одно приложение с ролями, Room, сетью, без полной бизнес-логики.

**Работы:**

- Kotlin + Compose + Hilt + Navigation
- Room database + SyncOperation outbox skeleton
- Retrofit + auth interceptor + Device-Id
- Экраны: login, device registration, connection status
- WebSocket client stub
- Repository pattern + SyncManager skeleton (start/stop, backoff)

**Приёмка:**

- Установка APK на планшет
- Логин и регистрация устройства против Mini PC / LAN IP
- UI показывает online/offline
- Перезапуск приложения сохраняет сессию/device config

**Оценка:** 4–6 дней

---

### Этап 3. Меню и кухонные направления

**Цель:** оператор управляет каталогом; устройства тянут справочники.

**Работы:**

- Backend: categories, products, kitchen_stations, product_availability
- API меню + versioning
- server_events `MENU_*`
- Android OPERATOR: CRUD UI категорий/блюд/стоп-листа
- Android: локальный кэш меню, sync pull справочников
- Kitchen: read-only доступ к названиям (для отображения позиций) без write UI

**Приёмка:**

- CRUD меню с версиями
- Стоп-лист скрывает блюдо для новых заказов
- Физическое удаление продукта из заказа — запрещено/блокируется
- Второе устройство получает обновления меню после sync

**Оценка:** 4–6 дней

---

### Этап 4. Order Processing

**Цель:** единый конвейер внутренних заказов со снимками и split по станциям.

**Работы:**

- Модели orders, order_items, order_events, order_sources
- `OrderProcessingService` + `PricingService` (базовый без сложных акций)
- Create order API + payment_confirmed правило
- Генерация внутреннего номера
- События ORDER_CREATED / ITEM_*
- Публикация server_events по station
- Android OPERATOR: создание заказа из локального меню, local-first + outbox
- Тесты: snapshots, uniqueness, status rollup

**Приёмка:**

- Внутренний заказ без `payment_confirmed` не становится PAID
- Позиции получают корректные station snapshots
- Повтор create с тем же operation_id не дублирует заказ
- Оператор видит локальный заказ до sync; кухня — после server accept

**Оценка:** 5–8 дней

---

### Этап 5. Кухонные планшеты

**Цель:** три цеха обрабатывают только свои позиции в realtime.

**Работы:**

- Kitchen API: list / status transitions
- Проверка station match + RBAC
- Compose UI: крупные кнопки, звук, сортировка по времени, history
- WS доставка + локальное сохранение карточек
- Пересчёт статуса заказа на сервере; оператор видит прогресс
- Защита UI от дублей карточек

**Приёмка:**

- HOT не видит COLD позиции
- NEW→ACCEPTED→PREPARING→READY работает
- Звук/выделение новых
- Offline после получения: карточки остаются
- Повтор события не клонирует карточку
- Все READY → order READY; complete у оператора → COMPLETED

**Оценка:** 5–7 дней

---

### Этап 6. Offline-First (углубление)

**Цель:** довести sync до production-инвариантов спеки §11.

**Работы:**

- Полный push/pull/ack контракт
- Идемпотентность sync_operations
- Gap-fill при WS out-of-order
- Восстановление IN_FLIGHT после crash
- Экран статуса синхронизации у оператора
- Хаос-тесты сети (airplane mode, kill server, duplicate posts)
- Conflict policy для menu versions

**Приёмка:** матрица из `SYNC.md` §11 (тесты 1–10) зелёная  
**Оценка:** 5–8 дней

---

### Этап 7. Лояльность

**Цель:** посетители, QR, бонусные транзакции.

**Работы:**

- customers, loyalty_cards, loyalty_transactions, loyalty_settings
- Scan API + камера на операторе
- LoyaltyService: redeem/accrual/adjust, no direct balance write
- Accrual on COMPLETED с идемпотентным ключом
- Учёт `bonuses_already_accrued` для будущих внешних заказов
- Offline: локальный поиск; miss → server; offline miss → сообщение

**Приёмка:**

- QR без ПДн
- Списание/начисление только транзакциями
- Повтор accrual не дублирует
- История операций доступна

**Оценка:** 4–6 дней

---

### Этап 8. Акции

**Цель:** полный PricingService со скидками.

**Работы:**

- promotions + M2M product/category
- Типы скидок из спеки §7
- Снимки применённой скидки в заказе
- Ограничения совместного применения с бонусами (settings)
- UI оператора: создание/редактирование
- Sync справочника акций

**Приёмка:**

- Изменение акции не меняет старые заказы
- Расчёт воспроизводим и покрыт тестами
- Personal discount для customer работает

**Оценка:** 3–5 дней

---

### Этап 9. Внешние источники

**Цель:** адаптер EXTERNAL_DATABASE без протечки схемы во внутренний домен.

**Работы:**

- Исследование существующей БД (отдельный discovery spike)
- Adapter → canonical DTO
- `/order-sources/import/` + mappings + import logs
- Unique (source, external_id)
- Маппинг товаров (коды/SKU → products)
- Прогон через OrderProcessingService

**Приёмка:**

- Повторный импорт → DUPLICATE
- Кухня получает позиции как от внутреннего заказа
- Сбой маппинга → FAILED log без частичного «грязного» заказа

**Оценка:** 5–10 дней (зависит от внешней БД)

---

### Этап 10. Финализация

**Цель:** готовность первой версии по §19.

**Работы:**

- backup.sh / restore.sh + проверка целостности
- Настройка Mini PC (static IP/DNS, автозапуск compose)
- Сборка release APK, установка на 4 планшета
- E2E прогон критериев §19
- Эксплуатационная документация (короткая)
- ORDER_PROCESSING.md / SECURITY.md при необходимости (из структуры спеки)

**Приёмка:** чеклист §19 полностью  
**Оценка:** 4–7 дней

---

## 4. Сводный timeline (ориентир)

| Этап | Оценка (раб. дни) |
|------|-------------------|
| 0 Каркас | 0.5–1 |
| 1 Backend infra | 3–5 |
| 2 Android base | 4–6 |
| 3 Menu | 4–6 |
| 4 Orders | 5–8 |
| 5 Kitchen | 5–7 |
| 6 Offline-first | 5–8 |
| 7 Loyalty | 4–6 |
| 8 Promotions | 3–5 |
| 9 External | 5–10 |
| 10 Finalize | 4–7 |
| **Итого** | **~43–69** |

Параллелизация: этап 2 можно начинать после стабилизации auth/devices этапа 1; этап 8 частично параллельно с 7 после Pricing hooks в 4.

---

## 5. Порядок ближайших действий после подтверждения

1. Утвердить docs (этот пакет) без изменений или со списком правок.
2. Этап 0: каркас репозитория.
3. Этап 1: backend + Docker.
4. Дальше строго по этапности с демо приёмки.

---

## 6. Потенциальные проблемы архитектуры

### 6.1. Высокий риск

| Проблема | Суть | Митигация |
|----------|------|-----------|
| Ложное ощущение offline multi-device | Кухня не видит offline-заказ оператора до server accept | Явно задокументировано; UI «ожидает синхронизации»; не обещать P2P |
| Дубли при сбоях sync | Повтор push/WS | UUID операций, unique constraints, applied_events, тесты § SYNC |
| Двойное начисление бонусов | COMPLETED + retry + external accrual | Стабильный operation_id; flag bonuses_already_accrued; append-only txs |
| Рассинхрон статуса заказа | Параллельные item updates | Пересчёт только на сервере; state machine; reject invalid transitions |

### 6.2. Средний риск

| Проблема | Суть | Митигация |
|----------|------|-----------|
| Конфликт стоп-листа и offline-заказа | Блюдо стало unavailable | Default: accept + audit warning (SYNC.md §7.3) |
| Раздувание server_events | Рост журнала | Retention/архивация после этапа 10; pull by seq; компактные payload |
| Номер заказа при offline create | Клиент не знает server number | Локальный temporary number / показ UUID short; canonical number после ACK |
| Часы устройств | client_timestamp вранье | Сервер ставит authoritative created_at; client ts только для UX sort hint |
| Room vs Postgres drift | Разные типы/precision Decimal | Единые DTO; деньги строкой; тесты округления |
| WS «тихий» обрыв | UI думает что online | Heartbeat + periodic pull + connectivity observer |

### 6.3. Низкий / будущий риск

| Проблема | Суть | Митигация |
|----------|------|-----------|
| Несколько операторских устройств | Конкурентные правки меню/бонусов | Server wins + version; баланс только серверно |
| Сложная внешняя БД | Долгий этап 9 | Anti-corruption layer; не блокировать этапы 1–8 |
| Кассы самообслуживания | Ещё один writer заказов | Уже заложен order_sources + OrderProcessing |
| Channels/Redis SPOF на Mini PC | Падение realtime | Pull остаётся; мониторинг; restart policy Docker |
| Backup restore + sync UUID | После restore клиенты шлют «новые» старые ops | Документировать: bump epoch / clear client outbox при disaster restore |

### 6.4. Продуктовые ограничения v1 (не баги)

- Нет приёма оплаты в приложении.
- Нет P2P sync между планшетами без сервера.
- Оператор не касса; заказы уже оплачены внешне или с явным confirm.
- Kiosk — только архитектурный задел.

---

## 7. Критерии готовности первой версии (контроль)

Копия §19 для трекинга:

- [ ] 4 планшета подключены к локальному серверу
- [ ] Оператор управляет меню
- [ ] Оператор создаёт внутренние заказы
- [ ] Split по кухонным направлениям
- [ ] Цех видит только свои позиции
- [ ] Кухня меняет статусы
- [ ] Оператор видит готовность
- [ ] Локальное сохранение заказов
- [ ] Sync после сбоев
- [ ] Нет дублей от повторных событий
- [ ] QR-карты
- [ ] Бонусы и скидки
- [ ] Акции
- [ ] Backup на сервере

---

## 8. Запрос подтверждения

Перед любой реализацией кода приложения требуется подтверждение:

1. Согласны ли с моделями и связями в `DATABASE.md`?
2. Согласны ли с политикой sync (кухня только после server accept; server wins на справочниках; accept+warning для offline vs стоп-лист)?
3. Согласны ли с поэтапным планом и тем, что этап 9 (внешняя БД) идёт после ядра?
4. Нужны ли правки API (доп. endpoints) до старта этапа 0/1?

**Ожидание:** подтверждение или список изменений к docs.  
После подтверждения начинать **Этап 0 → Этап 1**.
