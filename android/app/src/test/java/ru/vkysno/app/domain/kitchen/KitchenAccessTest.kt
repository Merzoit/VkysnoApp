package ru.vkysno.app.domain.kitchen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.domain.model.RegisteredDevice

class KitchenAccessTest {

    private fun device(
        role: String,
        type: String = "KITCHEN",
        station: String? = "HOT",
    ) = RegisteredDevice(
        id = "d1",
        name = "Pad",
        deviceType = type,
        role = role,
        kitchenStationCode = station,
        isActive = true,
        registeredAt = null,
        appVersion = null,
    )

    @Test
    fun `HOT COLD GRILL kitchen devices allowed`() {
        assertTrue(KitchenAccess.canOpenKitchenUi(device("KITCHEN", station = "HOT")))
        assertTrue(KitchenAccess.canOpenKitchenUi(device("KITCHEN", station = "COLD")))
        assertTrue(KitchenAccess.canOpenKitchenUi(device("KITCHEN", station = "GRILL")))
    }

    @Test
    fun `OPERATOR and ADMIN denied`() {
        assertFalse(KitchenAccess.canOpenKitchenUi(device("OPERATOR", type = "OPERATOR", station = null)))
        assertFalse(KitchenAccess.canOpenKitchenUi(device("ADMIN", type = "OPERATOR", station = null)))
    }

    @Test
    fun `kitchen without station denied`() {
        assertFalse(KitchenAccess.canOpenKitchenUi(device("KITCHEN", station = null)))
        assertFalse(KitchenAccess.canOpenKitchenUi(device("KITCHEN", station = "")))
    }
}
