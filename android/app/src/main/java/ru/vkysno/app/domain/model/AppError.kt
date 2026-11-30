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
            "Не удалось сохранить ключ устройства. Сервер мог использовать код — запросите новый код pairing"
        is Server -> message
        is Unknown -> message
    }
}
