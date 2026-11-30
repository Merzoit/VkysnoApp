package ru.vkysno.app.domain.kitchen

import ru.vkysno.app.domain.model.RegisteredDevice

object KitchenAccess {
    private val kitchenDeviceRoles = setOf("KITCHEN")
    private val knownStations = setOf("HOT", "COLD", "GRILL")

    fun canOpenKitchenUi(device: RegisteredDevice?): Boolean {
        if (device == null) return false
        if (device.role.uppercase() !in kitchenDeviceRoles) return false
        if (device.deviceType.uppercase() != "KITCHEN") return false
        val station = device.kitchenStationCode?.uppercase()?.trim().orEmpty()
        return station in knownStations
    }

    fun denialMessage(device: RegisteredDevice?): String {
        if (device == null) return "Устройство не зарегистрировано"
        val role = device.role.uppercase()
        if (role == "OPERATOR" || role == "ADMIN") {
            return "Кухонный интерфейс недоступен для роли «${device.role}». " +
                "Нужно устройство с ролью KITCHEN и станцией HOT/COLD/GRILL."
        }
        if (role != "KITCHEN" || device.deviceType.uppercase() != "KITCHEN") {
            return "Кухонный интерфейс недоступен для роли «${device.role}» " +
                "(тип «${device.deviceType}»)."
        }
        val station = device.kitchenStationCode?.trim().orEmpty()
        if (station.isEmpty()) {
            return "Кухонному устройству не назначена станция. " +
                "Назначьте активную станцию HOT/COLD/GRILL на сервере и повторите pairing."
        }
        if (station.uppercase() !in knownStations) {
            return "Неизвестная станция «$station». Ожидаются HOT, COLD или GRILL."
        }
        return "Кухонный интерфейс недоступен"
    }

    fun canUseKitchenApi(userRole: String?): Boolean {
        return userRole?.uppercase() == "KITCHEN"
    }

    fun stationCode(device: RegisteredDevice?): String? {
        val code = device?.kitchenStationCode?.uppercase()?.trim().orEmpty()
        return code.takeIf { it in knownStations }
    }
}
