package ru.vkysno.app.data.repository

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.Response
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.database.RegisteredDeviceEntity
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.security.SecureDeviceTokenStore
import ru.vkysno.app.core.security.SecureUserTokenStore
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.PairingDiagnostics
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.DeviceDto
import ru.vkysno.app.data.remote.dto.HeartbeatRequestDto
import ru.vkysno.app.data.remote.dto.PairDeviceResponseDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.repository.Result
import java.io.IOException

class DeviceRepositoryPairingTest {

    private val api = mockk<VkysnoApi>()
    private val preferences = mockk<AppPreferences>(relaxed = true)
    private val tokenStore = mockk<SecureDeviceTokenStore>(relaxed = true)
    private val userTokenStore = mockk<SecureUserTokenStore>(relaxed = true)
    private val dao = mockk<RegisteredDeviceDao>(relaxed = true)
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private val errorMapper = NetworkErrorMapper(moshi)
    private val pairingDiagnostics = io.mockk.spyk(PairingDiagnostics(moshi))

    private fun repository() = DeviceRepositoryImpl(
        api = api,
        preferences = preferences,
        tokenStore = tokenStore,
        userTokenStore = userTokenStore,
        deviceDao = dao,
        errorMapper = errorMapper,
        pairingDiagnostics = pairingDiagnostics,
    )

    private fun stubCommonFlows(pairedDevice: RegisteredDeviceEntity? = null, hasToken: Boolean = false) {
        coEvery { preferences.getOrCreateDeviceUuid() } returns "11111111-1111-1111-1111-111111111111"
        every { preferences.serverBaseUrl } returns flowOf("http://192.168.1.10:8000")
        every { preferences.lastHealthCheckAt } returns flowOf(null)
        every { preferences.deviceAuthRevoked } returns flowOf(false)
        every { tokenStore.hasToken } returns flowOf(hasToken)
        every { dao.observe() } returns flowOf(pairedDevice)
        coEvery { dao.get() } returns pairedDevice
    }

    private fun successPairResponse() = PairDeviceResponseDto(
        device = DeviceDto(
            id = "11111111-1111-1111-1111-111111111111",
            name = "Kitchen Hot 1",
            deviceType = "KITCHEN",
            role = "KITCHEN",
            kitchenStationCode = "HOT",
            isActive = true,
        ),
        deviceToken = "secret-once",
    )

    @Test
    fun `successful pairing saves token and device`() = runTest {
        stubCommonFlows()
        coEvery { api.pairDevice(any()) } returns Response.success(successPairResponse())

        val result = repository().pairDevice("AB12-CD34", "Kitchen Hot 1")
        assertTrue(result is Result.Success)
        coVerify(exactly = 1) { tokenStore.saveToken("secret-once") }
        coVerify(exactly = 1) { dao.upsert(any()) }
        coVerify(exactly = 1) { preferences.setDeviceAuthRevoked(false) }
    }

    @Test
    fun `keystore save failure returns TokenPersistFailed and cleans up`() = runTest {
        stubCommonFlows()
        coEvery { api.pairDevice(any()) } returns Response.success(successPairResponse())
        coEvery { tokenStore.saveToken(any()) } throws RuntimeException("keystore failed")

        val result = repository().pairDevice("AB12-CD34", "Kitchen Hot 1")
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.TokenPersistFailed)
        coVerify(exactly = 1) { tokenStore.clear() }
        coVerify(exactly = 1) { dao.clear() }
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

    @Test
    fun `room upsert failure cleans token and returns TokenPersistFailed`() = runTest {
        stubCommonFlows()
        coEvery { api.pairDevice(any()) } returns Response.success(successPairResponse())
        coEvery { dao.upsert(any()) } throws RuntimeException("room failed")

        val result = repository().pairDevice("AB12-CD34", "Kitchen Hot 1")
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.TokenPersistFailed)
        coVerify(exactly = 1) { tokenStore.saveToken("secret-once") }
        coVerify(exactly = 1) { tokenStore.clear() }
        coVerify(exactly = 1) { dao.clear() }
    }

    @Test
    fun `invalid pairing code maps to PairingCodeInvalid`() = runTest {
        stubCommonFlows()
        val body = """{"code":["Invalid or unavailable pairing code."]}"""
            .toResponseBody("application/json".toMediaType())
        coEvery { api.pairDevice(any()) } returns Response.error(400, body)

        val result = repository().pairDevice("BAD", "Device")
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.PairingCodeInvalid)
    }

    @Test
    fun `changing server url while paired is rejected`() = runTest {
        val entity = RegisteredDeviceEntity(
            id = "11111111-1111-1111-1111-111111111111",
            name = "Kitchen Hot 1",
            deviceType = "KITCHEN",
            role = "KITCHEN",
            kitchenStationCode = "HOT",
            isActive = true,
            registeredAt = null,
            appVersion = "1.0.0",
        )
        stubCommonFlows(pairedDevice = entity, hasToken = true)

        val result = repository().saveServerBaseUrl("http://10.0.0.2:8000")
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.ServerUrlChangeRequiresReset)
        coVerify(exactly = 0) { preferences.setServerBaseUrl(any()) }
    }

    @Test
    fun `same server url while paired is allowed`() = runTest {
        val entity = RegisteredDeviceEntity(
            id = "11111111-1111-1111-1111-111111111111",
            name = "Kitchen Hot 1",
            deviceType = "KITCHEN",
            role = "KITCHEN",
            kitchenStationCode = null,
            isActive = true,
            registeredAt = null,
            appVersion = "1.0.0",
        )
        stubCommonFlows(pairedDevice = entity, hasToken = true)

        val result = repository().saveServerBaseUrl("http://192.168.1.10:8000/")
        assertTrue(result is Result.Success)
        coVerify(exactly = 1) { preferences.setServerBaseUrl("http://192.168.1.10:8000") }
    }

    @Test
    fun `public http url is rejected even when not paired`() = runTest {
        stubCommonFlows()
        val result = repository().saveServerBaseUrl("http://8.8.8.8:8000")
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.InsecureServerUrl)
    }

    @Test
    fun `reconcile clears token without snapshot`() = runTest {
        stubCommonFlows(pairedDevice = null, hasToken = true)
        repository().reconcileLocalRegistration()
        coVerify(exactly = 1) { tokenStore.clear() }
        coVerify(exactly = 1) { dao.clear() }
        coVerify(exactly = 1) { preferences.clearRegistrationData() }
    }

    @Test
    fun `isPaired requires both token and snapshot`() = runTest {
        stubCommonFlows(pairedDevice = null, hasToken = true)
        assertEquals(false, repository().isPaired.first())
    }

    @Test
    fun `clearRegistration continues after room failure and reports error`() = runTest {
        stubCommonFlows()
        coEvery { dao.clear() } throws RuntimeException("room down")

        val result = repository().clearRegistration()
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.RegistrationClearFailed)
        coVerify(exactly = 1) { tokenStore.clear() }
        coVerify(exactly = 1) { userTokenStore.clear() }
        coVerify(exactly = 1) { preferences.clearRegistrationData() }
    }

    @Test
    fun `clearRegistration continues after token failure and reports error`() = runTest {
        stubCommonFlows()
        coEvery { tokenStore.clear() } throws RuntimeException("keystore down")

        val result = repository().clearRegistration()
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.RegistrationClearFailed)
        coVerify(exactly = 1) { dao.clear() }
        coVerify(exactly = 1) { preferences.clearRegistrationData() }
    }

    @Test
    fun `clearRegistration continues after prefs failure and reports error`() = runTest {
        stubCommonFlows()
        coEvery { preferences.clearRegistrationData() } throws RuntimeException("prefs down")

        val result = repository().clearRegistration()
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.RegistrationClearFailed)
        coVerify(exactly = 1) { dao.clear() }
        coVerify(exactly = 1) { tokenStore.clear() }
    }

    @Test
    fun `clearRegistration succeeds when all stages succeed`() = runTest {
        stubCommonFlows()
        val result = repository().clearRegistration()
        assertTrue(result is Result.Success)
        coVerify(exactly = 1) { dao.clear() }
        coVerify(exactly = 1) { tokenStore.clear() }
        coVerify(exactly = 1) { preferences.clearRegistrationData() }
    }

    @Test
    fun `clearRegistration propagates cancellation and skips later stages`() = runTest {
        stubCommonFlows()
        coEvery { dao.clear() } throws CancellationException("cancelled")

        try {
            repository().clearRegistration()
            fail("expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        coVerify(exactly = 1) { dao.clear() }
        coVerify(exactly = 0) { tokenStore.clear() }
        coVerify(exactly = 0) { preferences.clearRegistrationData() }
    }

    @Test
    fun `checkHealth propagates CancellationException`() = runTest {
        stubCommonFlows()
        coEvery { api.health() } throws CancellationException("cancelled")

        try {
            repository().checkHealth()
            fail("expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun `pairDevice propagates CancellationException from API`() = runTest {
        stubCommonFlows()
        coEvery { api.pairDevice(any()) } throws CancellationException("cancelled")

        try {
            repository().pairDevice("AB12-CD34", "Kitchen Hot 1")
            fail("expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        coVerify(exactly = 0) { tokenStore.saveToken(any()) }
    }

    @Test
    fun `pairDevice propagates CancellationException during token persist`() = runTest {
        stubCommonFlows()
        coEvery { api.pairDevice(any()) } returns Response.success(successPairResponse())
        coEvery { tokenStore.saveToken(any()) } throws CancellationException("cancelled")

        try {
            repository().pairDevice("AB12-CD34", "Kitchen Hot 1")
            fail("expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        coVerify(exactly = 0) { tokenStore.clear() }
        coVerify(exactly = 0) { dao.clear() }
    }

    @Test
    fun `sendHeartbeat propagates CancellationException`() = runTest {
        stubCommonFlows()
        coEvery { api.heartbeat(any<HeartbeatRequestDto>()) } throws CancellationException("cancelled")

        try {
            repository().sendHeartbeat()
            fail("expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun `checkHealth maps ordinary network errors to Failure`() = runTest {
        stubCommonFlows()
        coEvery { api.health() } throws IOException("offline")

        val result = repository().checkHealth()
        assertTrue(result is Result.Failure)
    }

    @Test
    fun `pairDevice network failure uses logNetworkFailure`() = runTest {
        stubCommonFlows()
        coEvery { api.pairDevice(any()) } throws IOException("offline")

        val result = repository().pairDevice("AB12-CD34", "Device")
        assertTrue(result is Result.Failure)
        io.mockk.verify(exactly = 1) { pairingDiagnostics.logNetworkFailure(any()) }
        io.mockk.verify(exactly = 0) { pairingDiagnostics.logSerializationFailure(any()) }
    }

    @Test
    fun `pairDevice serialization failure uses logSerializationFailure`() = runTest {
        stubCommonFlows()
        coEvery { api.pairDevice(any()) } throws com.squareup.moshi.JsonDataException("bad json")

        val result = repository().pairDevice("AB12-CD34", "Device")
        assertTrue(result is Result.Failure)
        io.mockk.verify(exactly = 1) { pairingDiagnostics.logSerializationFailure(any()) }
        io.mockk.verify(exactly = 0) { pairingDiagnostics.logNetworkFailure(any()) }
    }
}
