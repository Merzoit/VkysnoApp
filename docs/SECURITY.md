# Безопасность Restaurant POS

**Версия:** 1.1  
**Основание:** PROJECT_SPEC.md v2.2 §14–15  
**Контекст:** LAN ресторана, Mini PC, 4 планшета

---

## 1. Угрозы MVP

- Чужое устройство в Wi‑Fi без pairing  
- Kitchen UI с правами оператора  
- Replay операций / двойные бонусы  
- Подделка «оплаты» клиентским флагом  
- Утечка ПДн через QR/логи  
- Потеря данных Mini PC  

---

## 2. User JWT vs Device Token

| | User JWT | Device Token |
|--|----------|--------------|
| Выдача | `/auth/login/` | `/devices/pair/` после pairing code |
| Хранение сервер | refresh policy | **только hash** в `devices` |
| Хранение клиент | secure storage | secure storage |
| Отзыв | logout / blacklist | `POST /devices/{id}/revoke/` |
| Назначение | личность и RBAC пользователя | доверие к железу/роли устройства |

Оба могут требоваться совместно для чувствительных операций (создание заказа, confirm payment).

---

## 3. Pairing code

1. Только ADMIN создаёт код (TTL, device_type, station).  
2. Код хранится как hash; plaintext показывается один раз.  
3. Pair: проверка expiry / used / revoked → create device → issue token → invalidate code.  
4. Без валидного кода зарегистрировать устройство нельзя.  
5. ADMIN отзывает token: устройство теряет доступ к API.

Детали API: `API.md`.

---

## 4. Роли и права

| Роль | Права |
|------|-------|
| ADMIN | Pairing, revoke, settings, adjust, станции |
| OPERATOR | Меню, заказы, оплата confirm, лояльность, акции |
| KITCHEN | Статусы своей station, история цеха |

Серверная проверка обязательна. `device_permissions` — точечные исключения (cancel item).

---

## 5. Оплата и аудит

- Нет эквайринга и хранения карт.  
- PAID только после `PaymentConfirmationService`.  
- Обязательные поля аудита: method, reference?, paid_at, confirmed_by, confirmation_source.  
- Запись в `audit_logs` + поля на `orders`.  
- Клиентский boolean не доказательство.

---

## 6. Лояльность

- Redeem только online.  
- Баланс — транзакции, не прямая запись.  
- Идемпотентные operation id.

---

## 7. Секреты и хранение

- `.env` вне git; пароли hashed.  
- Device token / pairing plaintext не логировать.  
- QR = random token без ПДн.  
- Минимизация ПДн в server_events.

---

## 8. Локальная сеть

- Постоянный LAN IP/DNS сервера.  
- Интернет не требуется.  
- HTTP в закрытой LAN допустим для MVP с осознанным риском; HTTPS — предпочтительно при наличии локального CA.  
- Не публиковать API в интернет без отдельного решения.

---

## 9. Резервное копирование

- Авто + ручной backup PostgreSQL.  
- Несколько копий, проверка целостности, отдельный носитель.  
- Пробный restore; согласование outbox после disaster (SYNC.md).

---

## 10. После MVP

Адаптеры внешних источников: отдельные credentials, least privilege, audit импорта, без operator RBAC на kiosk.  
Код интеграций в MVP не добавлять.

---

## 11. Чеклист перед продом MVP

- [ ] Pairing + revoke проверены  
- [ ] JWT ≠ Device Token  
- [ ] Kitchen RBAC негативные тесты  
- [ ] Payment audit обязателен  
- [ ] Offline redeem невозможен  
- [ ] QR без ПДн  
- [ ] Backup + restore  
- [ ] Нет банковских данных  
