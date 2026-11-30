package ru.vkysno.app.data.remote.kitchen

import com.squareup.moshi.Moshi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.network.AuthInterceptor
import ru.vkysno.app.core.network.ServerUrlValidator
import ru.vkysno.app.core.security.SecureDeviceTokenStore
import ru.vkysno.app.core.security.TokenDecryptionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

enum class KitchenWsState {
    Disconnected,
    Connecting,
    Connected,
    Failed,
}

sealed class KitchenRealtimeEvent {
    data object ConnectionReady : KitchenRealtimeEvent()
    data class ItemsCreated(val orderId: String, val itemIds: List<String>) : KitchenRealtimeEvent()
    data class ItemStatusChanged(val itemId: String, val status: String) : KitchenRealtimeEvent()
    data class Error(val message: String) : KitchenRealtimeEvent()
}

/**
 * OkHttp WebSocket client for /ws/v1/kitchen/.
 * Auth via X-Device-Id / X-Device-Token handshake headers only — never query params.
 */
@Singleton
class KitchenWebSocketClient @Inject constructor(
    private val preferences: AppPreferences,
    private val tokenStore: SecureDeviceTokenStore,
    moshi: Moshi,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mapAdapter = moshi.adapter(Map::class.java)

    private val wsClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived socket
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val _state = MutableStateFlow(KitchenWsState.Disconnected)
    val state: StateFlow<KitchenWsState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<KitchenRealtimeEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<KitchenRealtimeEvent> = _events.asSharedFlow()

    private val started = AtomicBoolean(false)
    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var attempt = 0

    fun start() {
        if (!started.compareAndSet(false, true)) return
        attempt = 0
        connect()
    }

    fun stop() {
        started.set(false)
        reconnectJob?.cancel()
        reconnectJob = null
        socket?.close(1000, "client_stop")
        socket = null
        _state.value = KitchenWsState.Disconnected
    }

    private fun connect() {
        if (!started.get()) return
        reconnectJob?.cancel()
        scope.launch {
            try {
                _state.value = KitchenWsState.Connecting
                val base = preferences.serverBaseUrl.first()
                    ?: throw IllegalStateException("server url missing")
                val deny = ServerUrlValidator.denyReasonForBaseUrl(base)
                if (deny != null) throw IllegalStateException(deny)

                val wsUrl = toWebSocketUrl(base)
                val deviceId = preferences.getOrCreateDeviceUuid()
                val token = try {
                    tokenStore.readTokenOrNull()
                } catch (_: TokenDecryptionException) {
                    null
                }
                if (token.isNullOrBlank()) {
                    _state.value = KitchenWsState.Failed
                    _events.emit(KitchenRealtimeEvent.Error("Device token отсутствует"))
                    scheduleReconnect()
                    return@launch
                }

                val origin = base.trimEnd('/')
                val request = Request.Builder()
                    .url(wsUrl)
                    .header(AuthInterceptor.HEADER_DEVICE_ID, deviceId)
                    .header(AuthInterceptor.HEADER_DEVICE_TOKEN, token)
                    .header("Origin", origin)
                    .build()

                socket?.cancel()
                socket = wsClient.newWebSocket(request, Listener())
            } catch (e: Exception) {
                _state.value = KitchenWsState.Failed
                _events.emit(KitchenRealtimeEvent.Error(e.message ?: "WebSocket connect failed"))
                scheduleReconnect()
            }
        }
    }

    private fun scheduleReconnect() {
        if (!started.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val delayMs = (1000L * (1L shl attempt.coerceAtMost(5))).coerceAtMost(30_000L)
            attempt += 1
            delay(delayMs)
            if (isActive && started.get()) {
                connect()
            }
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            attempt = 0
            _state.value = KitchenWsState.Connected
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            scope.launch { handleMessage(text) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            scope.launch {
                _events.emit(KitchenRealtimeEvent.Error("binary_not_supported"))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            _state.value = KitchenWsState.Disconnected
            if (started.get()) scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            _state.value = KitchenWsState.Failed
            scope.launch {
                _events.emit(KitchenRealtimeEvent.Error(t.message ?: "websocket failure"))
            }
            if (started.get()) scheduleReconnect()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun handleMessage(text: String) {
        val map = try {
            mapAdapter.fromJson(text) as? Map<*, *>
        } catch (_: Exception) {
            null
        } ?: return
        val type = map["type"]?.toString().orEmpty()
        when (type) {
            "connection.ready" -> _events.emit(KitchenRealtimeEvent.ConnectionReady)
            "kitchen.items.created" -> {
                val data = map["data"] as? Map<*, *> ?: return
                val orderId = data["order_id"]?.toString().orEmpty()
                val items = (data["items"] as? List<*>).orEmpty()
                val ids = items.mapNotNull { (it as? Map<*, *>)?.get("id")?.toString() }
                _events.emit(KitchenRealtimeEvent.ItemsCreated(orderId, ids))
            }
            "kitchen.item.status_changed" -> {
                val data = map["data"] as? Map<*, *> ?: return
                val itemId = data["item_id"]?.toString().orEmpty()
                val status = data["status"]?.toString().orEmpty()
                if (itemId.isNotBlank()) {
                    _events.emit(KitchenRealtimeEvent.ItemStatusChanged(itemId, status))
                }
            }
            "pong" -> Unit
            "error" -> {
                val data = map["data"] as? Map<*, *>
                val code = data?.get("code")?.toString() ?: "error"
                _events.emit(KitchenRealtimeEvent.Error(code))
            }
        }
    }

    companion object {
        fun toWebSocketUrl(httpBase: String): String {
            val trimmed = httpBase.trim().trimEnd('/')
            val wsBase = when {
                trimmed.startsWith("https://", ignoreCase = true) ->
                    "wss://" + trimmed.removePrefix("https://").removePrefix("HTTPS://")
                trimmed.startsWith("http://", ignoreCase = true) ->
                    "ws://" + trimmed.removePrefix("http://").removePrefix("HTTP://")
                else -> "ws://$trimmed"
            }
            return "$wsBase/ws/v1/kitchen/"
        }
    }
}
