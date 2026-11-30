# План разработки Restaurant POS

**Версия:** 1.2  
**Основание:** PROJECT_SPEC.md v2.2 + docs  
**Статус:** ожидает подтверждения  
**MVP:** без EXTERNAL_DATABASE и без Kiosk

---

## 1. Документы (уже подготовлены)

| Файл | Назначение |
|------|------------|
| `PROJECT_SPEC.md` | ТЗ v2.2 |
| `docs/ARCHITECTURE.md` | Архитектура, 4 планшета |
| `docs/DATABASE.md` | Схема MVP |
| `docs/API.md` | API + pairing |
| `docs/SYNC.md` | Offline-first |
| `docs/ORDER_PROCESSING.md` | Жизненный цикл заказа |
| `docs/SECURITY.md` | Безопасность |
| `docs/DEVELOPMENT_PLAN.md` | Этот план |
| `README.md` | Обзор |

Документация ORDER_PROCESSING / SECURITY / README создаётся **на этапе подготовки**, не откладывается на финализацию.

Код приложения не пишется до подтверждения.

---

## 2. Объём MVP

### Входит

- Django + DRF + PostgreSQL (+ Redis/Channels)
- Pairing devices, User JWT, Device Token, RBAC
- 4 планшета: OPERATOR, HOT, COLD, GRILL
- Меню, стоп-лист, станции
- Заказы только `INTERNAL_OPERATOR`
- Кухня, статусы, WS/pull
- Offline-first (outbox, idempotency); запрет offline redeem
- Оплата вне приложения + серверный аудит confirm
- Акции, скидки, бонусы, QR
- Backup, APK, установка Mini PC
- Тесты по критериям §19

### Не входит (после MVP)

- EXTERNAL_DATABASE  
- SELF_SERVICE_KIOSK  
- Import API, mapping-таблицы, адаптеры  

---

## 3. Этапы MVP

### Этап 0 — Каркас (0.5–1 д)

Структура repo, Docker Postgres/Redis, пустые Django apps, `.env.example`.  
**Зависит от:** подтверждения docs.

### Этап 1 — Backend infra + security (3–5 д)

Users/roles, JWT, **pairing codes**, devices, revoke, heartbeat, RBAC, audit skeleton, сиды станций.  
**Приёмка:** нельзя зарегистрировать планшет без кода; revoke работает.

### Этап 2 — Android base (4–6 д)

Compose, Room, outbox skeleton, login, **pair screen**, connection status, SyncManager stub.  
**Приёмка (Android Foundation 5.1 — выполнено):** Gradle-проект, server URL + health, pairing + Keystore Device Token, AuthInterceptor, heartbeat foundation, Room snapshot устройства, тесты и `android/README.md`. Outbox/SyncManager/операторский UI — следующие этапы.  
**Зависит от:** этап 1.

### Этап 3 — Меню (4–6 д)

CRUD меню, availability, sync справочников.  
**Зависит от:** 1–2.

### Этап 4 — Orders INTERNAL (5–8 д)

OrderProcessing + Pricing (base), snapshots + menu_version, payment confirm + audit, conflict цен, Android create local-first.  
**Не делать:** import.  
**Зависит от:** этап 3.  
Сверка с `ORDER_PROCESSING.md` / `SECURITY.md`.

### Этап 5 — Кухня (5–7 д)

**4.1 Kitchen API foundation (backend):** list/detail/status по станции устройства, state machine, пересчёт cooking_status.  
**4.2 Kitchen realtime foundation:** WebSocket `/ws/v1/kitchen/`, on_commit publisher, station groups.  
Далее: Android UI HOT/COLD/GRILL, звук.  
**Зависит от:** этап 4.

### Этап 6 — Offline-first (5–8 д)

Push/pull/ack, тесты SYNC.md MVP (вкл. offline redeem forbid, price conflict).  
**Зависит от:** 4–5.

### Этап 7 — Лояльность (4–6 д)

QR, redeem online-only, accrual on COMPLETED.  
**Зависит от:** 4, желательно 6.

### Этап 8 — Акции (3–5 д)

Полный PricingService со скидками.  
**Зависит от:** 4, 7.

### Этап 9 — Финализация MVP (4–7 д)

Backup/restore, Mini PC, release APK ×4, E2E §19.  
**Зависит от:** 1–8.  
Без внешних интеграций.

---

## 4. Timeline MVP

| Этап | Дни |
|------|-----|
| 0 Каркас | 0.5–1 |
| 1 Backend + pairing | 3–5 |
| 2 Android base | 4–6 |
| 3 Menu | 4–6 |
| 4 Orders | 5–8 |
| 5 Kitchen | 5–7 |
| 6 Offline-first | 5–8 |
| 7 Loyalty | 4–6 |
| 8 Promotions | 3–5 |
| 9 Finalize | 4–7 |
| **Итого MVP** | **~38–59** |

---

## 5. После завершения MVP (отдельный backlog)

Не смешивать с критериями готовности MVP.

| ID | Содержание |
|----|------------|
| **P1** | Внешняя БД: discovery → адаптер → CreateOrderCommand → idempotency |
| **P2** | Kiosk: устройства/источник → адаптер → тот же core |
| **P3** | Прочие источники |

Оценка P1–P3 **не входит** в срок MVP.

---

## 6. Критерии готовности MVP (только)

- [ ] 4 отдельных планшета на локальном сервере  
- [ ] Pairing + revoke  
- [ ] Оператор: меню  
- [ ] Оператор: внутренние заказы  
- [ ] Split HOT/COLD/GRILL  
- [ ] Кухня: только свои позиции и статусы  
- [ ] Оператор видит готовность  
- [ ] Локальное сохранение + sync после сбоев  
- [ ] Нет дублей событий  
- [ ] Offline redeem запрещён; accrual после sync  
- [ ] Confirm payment с аудитом  
- [ ] QR, бонусы, скидки, акции  
- [ ] Backup  
- [ ] **Нет** зависимости от внешней БД / Kiosk  

---

## 7. Риски (кратко)

Offline multi-device без сервера; дубли sync; price conflict; payment spoofing (митигируется аудитом); нет P2P.

---

## 8. Запрос подтверждения

1. MVP = только INTERNAL_OPERATOR, без import-схемы — ок?  
2. Pairing code flow — ок?  
3. Offline: redeem forbid; accrual deferred — ок?  
4. Silent price rewrite запрещён; conflict → reject/оператор — ок?  
5. После «да» — Этап 0?

Код не начинать до ответа.
