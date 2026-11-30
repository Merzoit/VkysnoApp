package ru.vkysno.app.domain.model

sealed class AppError {
    data object Timeout : AppError()
    data object ServerUnreachable : AppError()
    data class Network(val message: String) : AppError()
    data object Unauthorized : AppError()
    data object RateLimited : AppError()
    data object PairingCodeInvalid : AppError()
    data object DeviceAlreadyRegistered : AppError()
    data object TokenPersistFailed : AppError()
    data object ServerUrlChangeRequiresReset : AppError()
    data class RegistrationClearFailed(val details: String) : AppError()
    data class InsecureServerUrl(val message: String) : AppError()
    data class Conflict(val code: String, val message: String) : AppError()
    data class Validation(val message: String, val code: String? = null) : AppError()
    data object LoginFailed : AppError()
    data object OperatorAccessDenied : AppError()
    data object KitchenAccessDenied : AppError()
    data class Server(val httpCode: Int, val message: String) : AppError()
    data class Unknown(val message: String) : AppError()

    fun toUserMessage(): String = when (this) {
        Timeout -> "Превышено время ожидания ответа сервера"
        ServerUnreachable -> "Сервер недоступен. Проверьте адрес и сеть"
        is Network -> message
        Unauthorized -> "Устройство не авторизовано. Требуется повторная регистрация"
        RateLimited -> "Слишком много попыток. Подождите и попробуйте снова"
        PairingCodeInvalid -> "Код недействителен, истёк или уже использован"
        DeviceAlreadyRegistered -> "Это устройство уже зарегистрировано"
        TokenPersistFailed ->
            "Не удалось сохранить данные регистрации. Сервер мог использовать код — запросите новый код pairing"
        ServerUrlChangeRequiresReset ->
            "Смена адреса сервера при активной регистрации запрещена. Сначала сбросьте регистрацию"
        is RegistrationClearFailed ->
            "Сброс регистрации выполнен не полностью. Повторите попытку. ($details)"
        is InsecureServerUrl -> message
        is Conflict -> message.ifBlank { "Конфликт данных ($code)" }
        is Validation -> message
        LoginFailed -> "Неверный логин или пароль"
        OperatorAccessDenied -> "Недостаточно прав для операторских операций"
        KitchenAccessDenied -> "Недостаточно прав для кухонных операций (нужна роль KITCHEN)"
        is Server -> message
        is Unknown -> message
    }
}
