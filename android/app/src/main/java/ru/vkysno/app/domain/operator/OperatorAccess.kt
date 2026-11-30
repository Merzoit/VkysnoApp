package ru.vkysno.app.domain.operator

import ru.vkysno.app.domain.model.RegisteredDevice

object OperatorAccess {
    private val allowedDeviceRoles = setOf("OPERATOR", "ADMIN")

    fun canOpenOperatorUi(device: RegisteredDevice?): Boolean {
        if (device == null) return false
        return device.role.uppercase() in allowedDeviceRoles
    }

    fun denialMessage(device: RegisteredDevice?): String {
        if (device == null) {
            return "Устройство не зарегистрировано"
        }
        return "Операторский интерфейс недоступен для роли «${device.role}» " +
            "(тип «${device.deviceType}»). Нужна регистрация как OPERATOR."
    }

    fun canUseOperatorApi(userRole: String?): Boolean {
        val role = userRole?.uppercase() ?: return false
        return role == "OPERATOR" || role == "ADMIN"
    }
}
