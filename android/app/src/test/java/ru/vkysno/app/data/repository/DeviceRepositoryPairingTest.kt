package ru.vkysno.app.data.repository

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.security.SecureDeviceTokenStore
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.DeviceDto
import ru.vkysno.app.data.remote.dto.PairDeviceResponseDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.repository.Result
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

class DeviceRepositoryPairingTest {

    private val api = mockk<VkysnoApi>()
    private val preferences = mockk<AppPreferences>(relaxed = true)
    private val tokenStore = mockk<SecureDeviceTokenStore>(relaxed = true)
    private val dao = mockk<RegisteredDeviceDao>(relaxed = true)
    private val errorMapper = NetworkErrorMapper(
        Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build(),
    )

    private fun repository() = DeviceRepositoryImpl(
        api = api,
        preferences = preferences,
        tokenStore = tokenStore,
        deviceDao = dao,
        errorMapper = errorMapper,
    )

    @Test
    fun `successful pairing saves token then device`() = runTest {
        coEvery { preferences.getOrCreateDeviceUuid() } returns "11111111-1111-1111-1111-111111111111"
        every { preferences.serverBaseUrl } returns flowOf("http://192.168.1.10:8000")
        every { preferences.lastHealthCheckAt } returns flowOf(null)
        every { tokenStore.hasToken } returns flowOf(false)
        every { dao.observe() } returns flowOf(null)

        coEvery { api.pairDevice(any()) } returns Response.success(
            PairDeviceResponseDto(
                device = DeviceDto(
                    id = "11111111-1111-1111-1111-111111111111",
                    name = "Kitchen Hot 1",
                    deviceType = "KITCHEN",
                    role = "KITCHEN",
                    kitchenStationCode = "HOT",
                    isActive = true,
                ),
                deviceToken = "secret-once",
            ),
        )

        val result = repository().pairDevice("AB12-CD34", "Kitchen Hot 1")
        assertTrue(result is Result.Success)
        coVerify(exactly = 1) { tokenStore.saveToken("secret-once") }
        coVerify(exactly = 1) { dao.upsert(any()) }
    }

    @Test
    fun `token save failure returns TokenPersistFailed and skips success`() = runTest {
        coEvery { preferences.getOrCreateDeviceUuid() } returns "11111111-1111-1111-1111-111111111111"
        every { preferences.serverBaseUrl } returns flowOf("http://192.168.1.10:8000")
        every { preferences.lastHealthCheckAt } returns flowOf(null)
        every { tokenStore.hasToken } returns flowOf(false)
        every { dao.observe() } returns flowOf(null)

        coEvery { api.pairDevice(any()) } returns Response.success(
            PairDeviceResponseDto(
                device = DeviceDto(
                    id = "11111111-1111-1111-1111-111111111111",
                    name = "Kitchen Hot 1",
                    deviceType = "KITCHEN",
                    role = "KITCHEN",
                ),
                deviceToken = "secret-once",
            ),
        )
        coEvery { tokenStore.saveToken(any()) } throws RuntimeException("keystore failed")

        val result = repository().pairDevice("AB12-CD34", "Kitchen Hot 1")
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.TokenPersistFailed)
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

    @Test
    fun `invalid pairing code maps to PairingCodeInvalid`() = runTest {
        coEvery { preferences.getOrCreateDeviceUuid() } returns "11111111-1111-1111-1111-111111111111"
        every { preferences.serverBaseUrl } returns flowOf("http://192.168.1.10:8000")
        every { preferences.lastHealthCheckAt } returns flowOf(null)
        every { tokenStore.hasToken } returns flowOf(false)
        every { dao.observe() } returns flowOf(null)

        val body = """{"code":["Invalid or unavailable pairing code."]}"""
            .toResponseBody("application/json".toMediaType())
        coEvery { api.pairDevice(any()) } returns Response.error(400, body)

        val result = repository().pairDevice("BAD", "Device")
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.PairingCodeInvalid)
    }
}
