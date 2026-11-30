# Синхронизация и offline-first

**Версия:** 1.2  
**Основание:** PROJECT_SPEC.md v2.2  
**MVP writer заказов:** только OPERATOR (`INTERNAL_OPERATOR`)

---

## 1. Ответственность

| Компонент | Роль |
|-----------|------|
| Room | Единственное локальное хранилище UI |
| Repository | Пишет Room + outbox |
| SyncManager | Единственный сетевой sync (push/pull/ack/WS) |
| `sync_operations` | Идемпотентный приём |
| `server_events` | Catch-up и realtime payload |
| `device_sync_state` | Cursor устройства |

UI не вызывает API мутаций в обход Repository/SyncManager.

---

## 2. Сетевые сценарии

| | Поведение |
|--|----------|
| **A** LAN без интернета | Полная работа в LAN |
| **B** Сервер недоступен | Локальные записи + outbox; нет обмена заказами между планшетами; ограничения по бонусам/оплате (ниже) |
| **C** Нет сети на устройстве | Как B для устройства; после reconnect — catch-up |

UI: Connected / Reconnecting / Offline + pending count.

---

## 3. Outbox

Local write → SyncOperation PENDING → push с backoff → ACKED / FAILED.

Типы MVP: `ORDER_CREATE`, `ORDER_CANCEL`, `ORDER_COMPLETE`, `ORDER_CONFIRM_PAYMENT`, `ITEM_*`, `ITEM_STATUS`, `MENU_*`, `PROMOTION_*`, `CUSTOMER_UPSERT`, `LOYALTY_ADJUST` (online), `AVAILABILITY_SET`.

`LOYALTY_REDEEM` **не ставится в outbox offline** — операция запрещена без сервера.

---

## 4. Идемпотентность (MVP)

1. Client `operation.id` до локального commit.  
2. Server unique `sync_operations.id` → повтор = cached result.  
3. `orders.id` уникален → повтор create не дублирует.  
4. Event apply по `seq`/`event.id` без дублей карточек кухни (`order_item.id`).  
5. Accrual: стабильный id `f("accrual", order_id)`.

Импорт внешних заказов / `external_order_mappings` / тесты повторного импорта — **не входят в обязательные сценарии v1**.

---

## 5. Политика бонусов (обязательная для MVP)

| Правило | Поведение |
|---------|-----------|
| Начисление без сервера | **Откладывается** до успешной sync после server-side `ORDER_COMPLETED` |
| Списание без сервера | **Запрещено** |
| Заказ со списанием | Нельзя принять/отправить, пока сервер не подтвердил redeem транзакционно |
| Баланс | Проверка и списание только на сервере в DB-транзакции |
| Offline reservation | Возможное будущее; **не MVP** |

Клиент при offline:

- может собрать заказ без бонусов;
- UI блокирует «оплатить бонусами» / показывает «нужен сервер»;
- не пишет оптимистичный redeem в локальный баланс как финальный.

---

## 6. Локальный снимок заказа и offline-цены

### 6.1. Обязательные поля локального снимка (до sync)

На каждую позицию / заказ:

- название товара  
- цена  
- скидка  
- кухонное направление  
- версия меню (`menu_version`)  
- время создания локального заказа (`client_created_at`)

### 6.2. При синхронизации

Сервер **не должен молча менять** цену (и прочие snapshot-поля) уже созданного и принятого заказа.

### 6.3. Политика конфликта устаревшей цены (ORDER_CREATE)

При push create сервер сравнивает `client_snapshot` с текущим каталогом / версией:

| Ситуация | Решение MVP |
|----------|-------------|
| Каталог совпадает со снимком | Accept; зафиксировать snapshots из проверенных данных |
| Цена/имя/станция на сервере новее, заказ ещё не accepted | **Не** принимать клиентские цены как silent truth. Варианты ответа: `PRICE_CONFLICT` / `MENU_VERSION_STALE` → клиент показывает оператору расхождение; повтор с актуальным меню **или** явный confirm «принять по цене сервера» / «зафиксировать клиентский снимок» отдельной политикой операции |
| Заказ уже accepted ранее (idempotent retry) | Вернуть существующий заказ **без** пересчёта цен |

Клиентский снимок **не** становится автоматически доверенной серверной ценой без проверки полномочий/правил сервиса.

Рекомендуемый default при CONFLICT: reject create с кодом конфликта (заказ остаётся PENDING локально до решения оператора), чтобы не подменять деньги молча.

Детали алгоритма — `ORDER_PROCESSING.md`.

---

## 7. Server Event Log + WS

- Monotonic `seq`; pull `after_seq`.  
- Targeting: ALL / OPERATOR / STATION / DEVICE.  
- WS: ускоритель; gap → pull; periodic pull 15–30s.  
- Меню: versioned upsert. Заказы: только события.

---

## 8. Конфликты (прочее)

| Тема | Политика |
|------|----------|
| Menu edit version | Server wins на справочнике; reject stale write |
| Item status | State machine; reject invalid; client overwrite from server |
| Стоп-лист vs offline create | Accept + audit warning **или** conflict — согласовать в OPS; default: accept with warning для уже собранного заказа без бонусов |
| Оплата | Только online confirm с аудитом (не outbox «payment_confirmed=true» без user) |

---

## 9. Целостность заказов при sync

- Кухня видит заказ после server accept.  
- Статусы — event ops, не full replace.  
- Confirm payment — отдельная операция с RBAC + audit fields.

---

## 10. Восстановление

App start: IN_FLIGHT → PENDING; pull; push; WS.  
Server restart безопасен благодаря UUID ops.

---

## 11. Тест-матрица MVP (обязательная)

| # | Сценарий | Ожидание |
|---|----------|----------|
| 1 | ORDER_CREATE ×2 | 1 order |
| 2 | WS duplicate | 1 kitchen card |
| 3 | Overlapping pull | нет дублей |
| 4 | ITEM_STATUS ×2 | один эффект |
| 5 | Accrual COMPLETED ×2 | 1 loyalty tx |
| 6 | Kill app IN_FLIGHT | retry без dup |
| 7 | Offline create → up | кухня видит один раз |
| 8 | Offline redeem attempt | UI/API forbid; заказ с бонусами не принят |
| 9 | Accrual while offline complete queued | начисление после sync complete |
| 10 | Stale menu_version on create | conflict / no silent price rewrite |
| 11 | Payment confirm | audit fields set; bare flag ignored |

Вне MVP: import external_id duplicate.

---

## 12. Инварианты

1. Local write first (где операция разрешена offline).  
2. UUID ops.  
3. Заказы — события.  
4. Нет offline redeem.  
5. Нет silent price rewrite.  
6. WS ⊂ Event Log recovery.
