package ru.vkysno.app.domain.operator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.domain.model.RegisteredDevice

class OperatorAccessTest {

    private fun device(role: String, type: String = role) = RegisteredDevice(
        id = "id",
        name = "dev",
        deviceType = type,
        role = role,
        kitchenStationCode = if (type == "KITCHEN") "HOT" else null,
        isActive = true,
        registeredAt = null,
        appVersion = "1.0.0",
    )

    @Test
    fun `OPERATOR and ADMIN devices can open operator ui`() {
        assertTrue(OperatorAccess.canOpenOperatorUi(device("OPERATOR")))
        assertTrue(OperatorAccess.canOpenOperatorUi(device("ADMIN")))
    }

    @Test
    fun `KITCHEN devices cannot open operator ui`() {
        assertFalse(OperatorAccess.canOpenOperatorUi(device("KITCHEN", "KITCHEN")))
        assertFalse(OperatorAccess.canUseOperatorApi("KITCHEN"))
        assertTrue(OperatorAccess.canUseOperatorApi("OPERATOR"))
        assertTrue(OperatorAccess.canUseOperatorApi("ADMIN"))
    }
}
