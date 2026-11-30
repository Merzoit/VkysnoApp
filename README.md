# Restaurant POS (VkysnoApp)

Локальная **offline-first** система автоматизации ресторана для Android-планшетов.

## Стек

| Слой | Технологии |
|------|------------|
| Backend | Python, Django, Django REST Framework, Django Channels |
| DB | PostgreSQL (+ Redis при необходимости для WS) |
| Android | Kotlin, Jetpack Compose, Room, SyncManager |
| Deploy | Mini PC, Docker Compose, локальная LAN |

## MVP (первая версия)

**Четыре планшета:** OPERATOR · HOT KITCHEN · COLD KITCHEN · GRILL  

**Источник заказов:** только `INTERNAL_OPERATOR` (создание оператором вручную).

Включено: меню, заказы, кухня, offline sync, статус оплаты с аудитом, скидки/акции, бонусы/QR, backup.

**Не входит в MVP:** интеграция с внешней БД (`EXTERNAL_DATABASE`), кассы (`SELF_SERVICE_KIOSK`), import API.

## Текущий статус разработки

Архитектурная документация и спецификация.  
Исходный код Backend/Android **ещё не реализуется** — ожидается подтверждение плана.

Спецификация: `PROJECT_SPEC.md` **v2.2**

## Документация

| Файл | Содержание |
|------|------------|
| [PROJECT_SPEC.md](PROJECT_SPEC.md) | ТЗ |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Архитектура |
| [docs/DATABASE.md](docs/DATABASE.md) | Схема БД MVP |
| [docs/API.md](docs/API.md) | HTTP/WS API, pairing |
| [docs/SYNC.md](docs/SYNC.md) | Offline-first, бонусы, цены |
| [docs/ORDER_PROCESSING.md](docs/ORDER_PROCESSING.md) | Жизненный цикл заказа |
| [docs/SECURITY.md](docs/SECURITY.md) | Auth, pairing, аудит, backup |
| [docs/DEVELOPMENT_PLAN.md](docs/DEVELOPMENT_PLAN.md) | Этапы MVP и backlog |

## Требования к запуску (после реализации)

- Mini PC: Docker, PostgreSQL, Redis, Django на постоянном LAN IP (пример `http://192.168.1.10:8000`)
- Android-планшеты в той же Wi‑Fi
- Регистрация устройств через pairing code (ADMIN)
- Интернет **не** обязателен

Скрипты `scripts/backup.sh` / `restore.sh` — на этапе инфраструктуры.

## Целевая структура репозитория

```text
VkysnoApp/
├── PROJECT_SPEC.md
├── README.md
├── docker-compose.yml      # этап 0
├── backend/                # этап 0+
├── android/                # этап 2+
├── docs/
└── scripts/
```

Сейчас: спецификация + docs.

## Принципы

1. Offline-first (с запретом offline-списания бонусов).  
2. Единый OrderProcessingService.  
3. Снимки цен и событийная модель заказа.  
4. Pairing + раздельные User JWT / Device Token.  
5. Будущие источники — адаптеры, без переписывания ядра.

## Репозиторий

https://github.com/Merzoit/VkysnoApp
