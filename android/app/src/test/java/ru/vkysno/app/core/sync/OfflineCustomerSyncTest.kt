package ru.vkysno.app.core.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import ru.vkysno.app.core.database.CustomerSyncStatus
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.RegisteredDeviceEntity
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.security.AesGcmCrypto
import ru.vkysno.app.core.security.CustomerSecrets
import ru.vkysno.app.core.work.SyncCoordinator
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.CustomerQrDto
import ru.vkysno.app.data.remote.dto.CustomerSyncDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.data.repository.CustomerRepositoryImpl
import ru.vkysno.app.data.repository.OperatorCreateOrderUseCaseImpl
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.CreateOrderItemDraft
import ru.vkysno.app.domain.repository.RegisterLocalCustomer
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OfflineCustomerSyncTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "offline-customers-${UUID.randomUUID()}.db"
    private lateinit var db: VkysnoDatabase
    private val api = mockk<VkysnoApi>()
    private val coordinator = mockk<SyncCoordinator>(relaxed = true)
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val secrets = CustomerSecrets({ AesGcmCrypto.encrypt(it, key) }, { AesGcmCrypto.decrypt(it, key) })
    private var now = 1_000_000L
    private val serverId = UUID.randomUUID().toString()
    private val matchId = UUID.randomUUID().toString()

    @Before
    fun setup() = runBlocking {
        open()
        db.registeredDeviceDao().upsert(RegisteredDeviceEntity("pos", "POS", "OPERATOR", "OPERATOR", null, true, null, null))
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    private fun open() {
        db = Room.databaseBuilder(context, VkysnoDatabase::class.java, name).allowMainThreadQueries().build()
    }

    private fun repository() = CustomerRepositoryImpl(db, coordinator, secrets, moshi)

    private fun engine() = SyncEngine(
        db, db.outboxDao(), db.localOrderDao(), db.kitchenItemDao(), db.registeredDeviceDao(), db.syncStateDao(),
        OutboxHttpSender(api, moshi, NetworkErrorMapper(moshi), secrets),
        KitchenStatusPayloadFactory(moshi), KitchenTaskOutboxLinker(db.outboxDao(), db.kitchenItemDao()),
        SyncClock { now },
    )

    private fun input() = RegisterLocalCustomer(
        operationId = UUID.randomUUID().toString(), firstName = "Test", phone = "8 (999) 123-45-67",
        birthDate = LocalDate.of(1990, 1, 1), consentAccepted = true, consentVersion = "v1",
        acceptedAt = Instant.parse("2025-01-02T03:04:05Z"), marketingConsent = false, operatorId = "pos-operator",
    )

    private fun orderDraft(localId: String?) = CreateOrderDraft(
        orderId = UUID.randomUUID().toString(), operationId = UUID.randomUUID().toString(),
        clientCreatedAt = "2025-01-02T03:04:05Z", menuVersion = 1, comment = "",
        items = listOf(CreateOrderItemDraft("item", "product", 1, "", "Soup", 500L, "HOT", 1)),
        customerLocalId = localId,
    )

    private fun orderUseCase() = OperatorCreateOrderUseCaseImpl(
        db, db.localOrderDao(), db.outboxDao(), db.registeredDeviceDao(),
        CreateOrderPayloadFactory(moshi), engine(), coordinator,
    )

    @Test
    fun offlineRegistrationIsAtomicIdempotentAndEncrypted() = runBlocking {
        val input = input()
        val row = repository().register(input)
        val outbox = db.outboxDao().getById(input.operationId)!!
        val qr = repository().qrForDisplay(row.localId)!!
        assertTrue(CustomerSecrets.validQr(qr))
        assertEquals(32, java.util.Base64.getUrlDecoder().decode(qr).size)
        assertEquals(64, (1..64).map { secrets.newQr() }.toSet().size)
        assertFalse(row.encryptedQr.contains(qr))
        assertFalse(outbox.payload.contains(qr))
        assertFalse(outbox.payload.contains(row.phone))
        assertEquals(OutboxPayloadHasher.sha256Hex(secrets.open(outbox.payload)), outbox.payloadHash)
        val consent = db.localCustomerDao().consents(row.localId)
        assertEquals(listOf(false, true), consent.map { it.accepted })
        assertEquals(input.operatorId, consent.last().operatorId)
        assertEquals(row, repository().register(input))
        assertEquals(outbox, db.outboxDao().getById(input.operationId))
        assertTrue(runCatching { repository().register(input.copy(firstName = "Other")) }.isFailure)
        coVerify(exactly = 0) { api.syncCustomer(any()) }
        verify(atLeast = 1) { coordinator.requestSyncAfterEnqueue() }
    }

    @Test
    fun outboxInsertFailureRollsBackCustomerAndConsents() = runBlocking {
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_customer_outbox BEFORE INSERT ON outbox_operation
            WHEN NEW.operationType = 'CUSTOMER_REGISTER'
            BEGIN SELECT RAISE(ABORT, 'test rejection'); END
        """.trimIndent())
        val input = input()
        assertTrue(runCatching { repository().register(input) }.isFailure)
        assertNull(db.localCustomerDao().byOperation(input.operationId))
        assertNull(db.outboxDao().getById(input.operationId))
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM local_customer_consent").use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
        verify(exactly = 0) { coordinator.requestSyncAfterEnqueue() }
    }

    @Test
    fun timeoutAndProcessReopenReplayIdenticalBodyBeforeDependentOrder() = runBlocking {
        val row = repository().register(input())
        val qr = repository().qrForDisplay(row.localId)
        val draft = orderDraft(row.localId)
        assertNull(orderUseCase().enqueueIfNeeded(draft))
        assertEquals(row.operationId, db.outboxDao().getById(draft.operationId)!!.dependsOnOperationId)
        val bodies = mutableListOf<String>()
        coEvery { api.syncCustomer(any()) } coAnswers {
            bodies.add(Buffer().also { firstArg<okhttp3.RequestBody>().writeTo(it) }.readUtf8())
            if (bodies.size == 1) throw SocketTimeoutException("fixture")
            Response.success(CustomerSyncDto(serverId, "ACTIVE", "ACTIVE", true))
        }
        coEvery { api.createOrder(any()) } coAnswers {
            assertEquals(row.localId, firstArg<ru.vkysno.app.data.remote.dto.CreateOrderRequestDto>().customerLocalId)
            Response.success(OrderDto(draft.orderId, 42, paymentStatus = "UNPAID", cookingStatus = "NEW", subtotal = 500, total = 500))
        }
        engine().flush()
        assertEquals(OutboxStatus.UNKNOWN_RESULT, db.outboxDao().getById(row.operationId)!!.status)
        coVerify(exactly = 0) { api.createOrder(any()) }
        db.close()
        open()
        now = db.outboxDao().getById(row.operationId)!!.nextRetryAtEpochMs!!
        assertEquals(2, engine().flush().confirmed)
        assertEquals(2, bodies.size)
        assertEquals(bodies[0], bodies[1])
        assertEquals(serverId, repository().get(row.localId)!!.serverId)
        assertEquals(qr, repository().qrForDisplay(row.localId))
        assertEquals(row.localId, db.localOrderDao().getOrder(draft.orderId)!!.customerLocalId)
        assertFalse(CreateOrderPayloadFactory(moshi).toJson(orderDraft(null)).contains("customer_local_id"))
    }

    @Test
    fun staleCustomerLeaseRecoversWithoutChangingPayload() = runBlocking {
        val row = repository().register(input())
        val outbox = db.outboxDao().tryClaim(row.operationId, now, "dead-process", now + 1)!!
        db.close()
        open()
        now += 1
        coEvery { api.syncCustomer(any()) } returns Response.success(CustomerSyncDto(serverId, "ACTIVE", "ACTIVE", true))
        assertEquals(1, engine().flush().recoveredStale)
        assertEquals(outbox.payload, db.outboxDao().getById(row.operationId)!!.payload)
        assertEquals(serverId, repository().get(row.localId)!!.serverId)
    }

    @Test
    fun pendingMatchUnlocksOrderAndCanonicalQrIsSavedOnlyAfterValidation() = runBlocking {
        val row = repository().register(input())
        val draft = orderDraft(row.localId)
        assertNull(orderUseCase().enqueueIfNeeded(draft))
        coEvery { api.syncCustomer(any()) } returns Response.error(
            409, """{"error":{"code":"CUSTOMER_MATCH_REQUIRED","details":{"match_id":"$matchId","status":"PENDING"}}}"""
                .toResponseBody("application/json".toMediaType()),
        )
        coEvery { api.createOrder(any()) } returns Response.success(
            OrderDto(draft.orderId, 42, paymentStatus = "UNPAID", cookingStatus = "NEW", subtotal = 500, total = 500),
        )
        engine().flush()
        val pending = repository().get(row.localId)!!
        assertEquals(CustomerSyncStatus.MATCH_REQUIRED.name, pending.syncStatus)
        assertEquals(matchId, pending.matchRequestId)
        assertNull(pending.serverId)
        assertEquals(row.encryptedQr, pending.encryptedQr)
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById(draft.operationId)!!.status)
        engine().flush()
        coVerify(exactly = 1) { api.syncCustomer(any()) }
        coEvery { api.syncCustomer(any()) } returns Response.success(CustomerSyncDto(serverId, "ACTIVE", "REVOKED", false))
        val canonical = secrets.newQr()
        coEvery { api.customerQr(row.localId) } returns Response.success(CustomerQrDto(UUID.randomUUID().toString(), canonical))
        assertTrue(repository().retryMatch(row.localId))
        engine().flush()
        val waiting = repository().get(row.localId)!!
        assertEquals(CustomerSyncStatus.QR_PENDING.name, waiting.syncStatus)
        assertEquals(serverId, waiting.serverId)
        assertEquals(row.encryptedQr, waiting.encryptedQr)
        assertNull(repository().qrForDisplay(row.localId))
        coEvery { api.customerQr(row.localId) } returns Response.success(CustomerQrDto(serverId, canonical))
        assertTrue(repository().retryMatch(row.localId))
        engine().flush()
        assertEquals(canonical, repository().qrForDisplay(row.localId))
        assertEquals(CustomerSyncStatus.SYNCED.name, repository().get(row.localId)!!.syncStatus)
        assertEquals(row.localId, db.localOrderDao().getOrder(draft.orderId)!!.customerLocalId)
    }

    @Test
    fun unrelatedConflictDoesNotReleaseOrder() = runBlocking {
        val row = repository().register(input())
        val draft = orderDraft(row.localId)
        assertNull(orderUseCase().enqueueIfNeeded(draft))
        coEvery { api.syncCustomer(any()) } returns Response.error(
            409, """{"error":{"code":"QR_TOKEN_CONFLICT","message":"fixture"}}""".toResponseBody(),
        )
        engine().flush()
        coVerify(exactly = 0) { api.createOrder(any()) }
        assertEquals(CustomerSyncStatus.CONFLICT.name, repository().get(row.localId)!!.syncStatus)
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById(draft.operationId)!!.status)
        assertEquals(row.localId, db.localOrderDao().getOrder(draft.orderId)!!.customerLocalId)
    }
}
