# VkysnoApp — Android Foundation

Базовая Android-инфраструктура: настройка локального сервера, pairing устройства, шифрование Device Token, heartbeat, Room skeleton.

Полноценные экраны оператора/кухни, заказы, WebSocket и sync — **не входят** в этот этап.

## Требования к окружению

- Android Studio Ladybug (2024.2+) или новее
- JDK 17
- Android SDK 35 (устанавливается через SDK Manager)
- Backend VkysnoApp в локальной сети (Docker Compose)

## Открыть проект

1. Android Studio → **Open** → каталог `android/` (не корень монорепозитория).
2. Дождаться Gradle Sync.
3. При необходимости создать `local.properties` из `local.properties.example` с путём к SDK.

## Сборка APK

```bash
cd android
./gradlew :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`

Windows:

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

## Тесты

```bash
# Unit-тесты (JVM / Robolectric)
./gradlew :app:testDebugUnitTest

# Instrumented (нужен эмулятор или устройство)
./gradlew :app:connectedDebugAndroidTest
```

## Указать IP локального сервера

При первом запуске приложение показывает экран настройки:

1. Введите адрес, например `http://192.168.1.10:8000` (порт backend по умолчанию `8000`).
2. Нажмите **Проверить соединение** (`GET /api/health/`).
3. При успехе перейдите к pairing.

Адрес можно изменить в **Настройки** только если устройство **не** зарегистрировано. При активной регистрации смена URL запрещена — сначала сброс регистрации (токен/Keystore/Room), затем новый адрес. IP **не зашит** в код.

> **HTTP policy:** cleartext HTTP разрешён только для частных LAN IP (`10/8`, `172.16/12`, `192.168/16`), loopback и IPv6 ULA/link-local. Публичные IP и произвольные HTTP-домены запрещены (нужен HTTPS). Проверка выполняется в валидаторе URL и на сетевом уровне; автоматические redirect отключены, чтобы Device Token не ушёл на другой host.

## Привязать планшет (pairing)

1. На сервере ADMIN создаёт pairing code: `POST /api/v1/devices/pairing-codes/`.
2. На планшете введите код и название устройства.
3. Приложение отправит `POST /api/v1/devices/pair/` **без** Device Token.
4. Тип устройства, роль и кухонная станция приходят **только с сервера**.
5. Device Token сразу шифруется (AES/GCM + Android Keystore) и сохраняется; в UI/логах **не показывается**.

Повторно использовать тот же код нельзя — нужен новый код.

## Сброс регистрации

Настройки → **Сбросить регистрацию**.

Удаляется:

- Device UUID
- зашифрованный Device Token + ключ Keystore
- локальная запись об устройстве в Room
- расписание heartbeat WorkManager

Адрес сервера сохраняется для удобства повторной привязки.

## Что хранится локально

| Данные | Где | Секрет? |
|--------|-----|---------|
| Server base URL | DataStore | нет |
| Device UUID | DataStore | нет |
| Device Token (ciphertext + IV) | DataStore | да (шифротекст) |
| AES-ключ | Android Keystore | да |
| Snapshot устройства (имя, тип, роль, станция) | Room | нет |

Device Token **не** хранится в SharedPreferences, Room, BuildConfig или исходниках.

## Защита Device Token

1. Ключ `AES-256` создаётся в Android Keystore (`AES/GCM/NoPadding`).
2. Токен шифруется до записи в DataStore.
3. Расшифрование только в `SecureDeviceTokenStore` / `AuthInterceptor`.
4. OkHttp в debug логирует только BASIC (без body); заголовок `X-Device-Token` редактируется. В release сетевое логирование отключено.
5. Если сохранение токена после успешного pairing упало — UI показывает критическую ошибку (нужен новый код), без «успешной регистрации».

## Device Authentication

Защищённые запросы получают:

- `X-Device-Id`
- `X-Device-Token`

Публичные (`/api/health/`, `/api/v1/devices/pair/`) — без этих заголовков. User JWT зарезервирован для отдельного interceptor.

## Heartbeat

`POST /api/v1/devices/heartbeat/` с Device headers и `app_version`.  
Основа периодического запуска — WorkManager (`HeartbeatScheduler`, интервал ≥ 15 мин). UI не блокируется.

## Офлайн-клиенты (Stage 5.3)

Android POS сохраняет профиль, согласия и операцию регистрации в одной
транзакции Room. Для каждой регистрации вызывающий код один раз создаёт UUID
операции и передаёт его в `CustomerRepository.register` при всех повторах.
Обязательное согласие хранится отдельно от маркетингового. Идентификатор
сотрудника передаётся, если он доступен вызывающему коду.

Локальный клиент получает случайный QR из 32 байт. QR и замороженное
тело регистрации шифруются отдельным ключом Android Keystore.
`CreateOrderDraft.customerLocalId` связывает заказ с клиентом. Заказ можно
сохранить сразу. Отправка начинается после того, как сервер узнает локальный ID.

При `MATCH_REQUIRED` клиент сохраняет локальный QR и ждёт подтверждения телефона
в клиентском канале. `CustomerRepository.retryMatch` ставит исходную операцию
в очередь повторно. При `QR_PENDING` серверный профиль уже известен. QR можно
показать после получения и проверки нового токена. Экран регистрации, поиска,
выбора клиента и сканирования QR входят в последующие этапы.
[Состояния и архитектура синхронизации](../docs/OFFLINE_SYNC_ARCHITECTURE.md).
