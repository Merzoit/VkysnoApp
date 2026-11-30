package ru.vkysno.app.feature.kitchen.board

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.vkysno.app.data.remote.kitchen.KitchenRealtimeEvent
import ru.vkysno.app.data.remote.kitchen.KitchenWebSocketClient
import ru.vkysno.app.data.remote.kitchen.KitchenWsState
import ru.vkysno.app.domain.kitchen.KitchenAccess
import ru.vkysno.app.domain.kitchen.KitchenStatusErrorClassifier
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.KitchenStatusUpdateDraft
import ru.vkysno.app.domain.model.KitchenStatusTransitions
import ru.vkysno.app.domain.model.PendingKitchenStatusOp
import ru.vkysno.app.domain.operator.OperationErrorKind
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.KitchenRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.kitchen.BeginStatusOpResult
import ru.vkysno.app.feature.kitchen.KitchenPendingOps
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

data class KitchenBoardUiState(
    val stationCode: String = "",
    val newItems: List<KitchenItemUi> = emptyList(),
    val preparingItems: List<KitchenItemUi> = emptyList(),
    val readyItems: List<KitchenItemUi> = emptyList(),
    val cancelledItems: List<KitchenItemUi> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val actionMessage: String? = null,
    val lastUpdatedAt: String? = null,
    val restOnline: Boolean = true,
    val wsState: KitchenWsState = KitchenWsState.Disconnected,
    val accessDeniedMessage: String? = null,
)

data class KitchenItemUi(
    val item: KitchenItem,
    val waitingLabel: String,
    val isUpdating: Boolean,
    val unknownResult: Boolean,
    val idempotencyConflict: Boolean,
    val pendingTarget: KitchenItemStatus?,
    val actions: List<KitchenItemStatus>,
    val statusHint: String? = null,
)

@HiltViewModel
class KitchenBoardViewModel @Inject constructor(
    private val kitchenRepository: KitchenRepository,
    private val deviceRepository: DeviceRepository,
    private val pendingOps: KitchenPendingOps,
    private val webSocketClient: KitchenWebSocketClient,
) : ViewModel() {

    private val items = MutableStateFlow<List<KitchenItem>>(emptyList())
    private val stationCode = MutableStateFlow("")
    private val local = MutableStateFlow(LocalSlice(isLoading = true))
    private val inFlightIds = MutableStateFlow<Set<String>>(emptySet())
    private val inFlightGuard = ConcurrentHashMap.newKeySet<String>()

    val state: StateFlow<KitchenBoardUiState> = combine(
        combine(
            combine(items, stationCode, local, inFlightIds) { itemList, station, loc, inFlight ->
                BoardSlice(itemList, station, loc, inFlight)
            },
            pendingOps.revision,
        ) { board, _ -> board },
        webSocketClient.state,
        deviceRepository.registeredDevice,
    ) { board, ws, device ->
        val accessDenied = when {
            !KitchenAccess.canOpenKitchenUi(device) -> KitchenAccess.denialMessage(device)
            else -> null
        }
        val uiItems = board.itemList.map { toUi(it, board.inFlight) }
        KitchenBoardUiState(
            stationCode = board.station.ifBlank { KitchenAccess.stationCode(device).orEmpty() },
            newItems = uiItems.filter { it.item.status == KitchenItemStatus.NEW },
            preparingItems = uiItems.filter { it.item.status == KitchenItemStatus.PREPARING },
            readyItems = uiItems.filter { it.item.status == KitchenItemStatus.READY },
            cancelledItems = uiItems.filter { it.item.status == KitchenItemStatus.CANCELLED },
            isLoading = board.local.isLoading,
            errorMessage = board.local.errorMessage,
            actionMessage = board.local.actionMessage,
            lastUpdatedAt = board.local.lastUpdatedAt,
            restOnline = board.local.restOnline,
            wsState = ws,
            accessDeniedMessage = accessDenied,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), KitchenBoardUiState(isLoading = true))

    init {
        refresh()
        webSocketClient.start()
        viewModelScope.launch {
            webSocketClient.events.collect { event ->
                when (event) {
                    KitchenRealtimeEvent.ConnectionReady,
                    is KitchenRealtimeEvent.ItemsCreated,
                    is KitchenRealtimeEvent.ItemStatusChanged,
                    -> refresh(silent = true)
                    is KitchenRealtimeEvent.Error -> {
                        local.update {
                            it.copy(
                                actionMessage = "WebSocket: ${event.message}. REST продолжает работать.",
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        webSocketClient.stop()
        super.onCleared()
    }

    fun refresh(silent: Boolean = false) {
        viewModelScope.launch {
            if (!silent) {
                local.update { it.copy(isLoading = true, errorMessage = null) }
            }
            when (val result = kitchenRepository.loadBoard()) {
                is Result.Success -> {
                    stationCode.value = result.data.stationCode
                    items.value = result.data.items
                    applyReconcile(result.data.items)
                    local.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = null,
                            restOnline = true,
                            lastUpdatedAt = Instant.now().toString(),
                        )
                    }
                }
                is Result.Failure -> {
                    local.update {
                        it.copy(
                            isLoading = false,
                            restOnline = false,
                            errorMessage = result.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }

    fun changeStatus(itemId: String, target: KitchenItemStatus) {
        if (!inFlightGuard.add(itemId)) return
        inFlightIds.update { it + itemId }
        viewModelScope.launch {
            try {
                val current = items.value.firstOrNull { it.id == itemId }
                if (current == null) {
                    refreshItem(itemId)
                    return@launch
                }
                if (!KitchenStatusTransitions.canTransition(current.status, target) &&
                    current.status != target
                ) {
                    local.update {
                        it.copy(actionMessage = "Переход ${current.status} → $target недопустим")
                    }
                    refreshItem(itemId)
                    return@launch
                }

                when (
                    val begin = pendingOps.beginOrReuse(
                        itemId = itemId,
                        targetStatus = target,
                        baselineStatus = current.status,
                    )
                ) {
                    is BeginStatusOpResult.BlockedByIdempotencyConflict -> {
                        local.update {
                            it.copy(
                                actionMessage = "Конфликт идемпотентности по позиции. " +
                                    "Все действия заблокированы — новую операцию создавать нельзя.",
                            )
                        }
                        return@launch
                    }
                    is BeginStatusOpResult.BlockedByPendingOperation -> {
                        local.update {
                            it.copy(
                                actionMessage = "Сначала разрешите предыдущую операцию " +
                                    "(${begin.op.targetStatus}). Результат прошлого запроса неизвестен " +
                                    "или операция ещё не завершена. Новый UUID не создан.",
                            )
                        }
                        return@launch
                    }
                    is BeginStatusOpResult.Created,
                    is BeginStatusOpResult.Reused,
                    -> {
                        val pending = when (begin) {
                            is BeginStatusOpResult.Created -> begin.op
                            is BeginStatusOpResult.Reused -> begin.op
                            else -> error("unreachable")
                        }
                        submitStatusUpdate(pending)
                    }
                }
            } finally {
                inFlightGuard.remove(itemId)
                inFlightIds.update { it - itemId }
            }
        }
    }

    private suspend fun submitStatusUpdate(pending: PendingKitchenStatusOp) {
        // No optimistic update — wait for server confirmation.
        val draft = KitchenStatusUpdateDraft(
            itemId = pending.itemId,
            targetStatus = pending.targetStatus,
            operationId = pending.operationId,
        )
        when (val result = kitchenRepository.updateStatus(draft)) {
            is Result.Success -> {
                pendingOps.clear(pending.itemId)
                upsertItem(result.data)
                local.update {
                    it.copy(
                        actionMessage = null,
                        lastUpdatedAt = Instant.now().toString(),
                        restOnline = true,
                    )
                }
            }
            is Result.Failure -> handleStatusFailure(pending.itemId, result.error)
        }
    }

    private suspend fun handleStatusFailure(itemId: String, error: AppError) {
        when (KitchenStatusErrorClassifier.classify(error)) {
            OperationErrorKind.UnknownOutcome -> {
                pendingOps.markUnknown(itemId)
                // Now that the outcome is unknown, reconcile against authoritative state.
                val serverItems = when (val fetched = kitchenRepository.getItem(itemId)) {
                    is Result.Success -> {
                        upsertItem(fetched.data)
                        listOf(fetched.data)
                    }
                    is Result.Failure -> items.value
                }
                applyReconcile(serverItems)
                if (pendingOps.get(itemId) == null) {
                    local.update {
                        it.copy(
                            actionMessage = null,
                            restOnline = error !is AppError.Unauthorized,
                            lastUpdatedAt = Instant.now().toString(),
                        )
                    }
                } else if (local.value.actionMessage == null ||
                    local.value.actionMessage?.contains("незавершённая операция") != true
                ) {
                    local.update {
                        it.copy(
                            actionMessage = "Результат смены статуса неизвестен. " +
                                "Повторите то же действие — operation_id не изменится.",
                            restOnline = error !is AppError.Unauthorized,
                        )
                    }
                } else {
                    local.update {
                        it.copy(restOnline = error !is AppError.Unauthorized)
                    }
                }
            }
            OperationErrorKind.IdempotencyConflict -> {
                pendingOps.markIdempotencyConflict(itemId)
                refreshItem(itemId)
                local.update {
                    it.copy(
                        actionMessage = "Конфликт идемпотентности (${(error as? AppError.Conflict)?.code}). " +
                            "Операция сохранена, новую создавать нельзя.",
                    )
                }
            }
            OperationErrorKind.FinalFailure -> {
                pendingOps.clear(itemId)
                refreshItem(itemId)
                local.update {
                    it.copy(actionMessage = "Статус не изменён: ${error.toUserMessage()}")
                }
            }
        }
    }

    private suspend fun refreshItem(itemId: String) {
        when (val result = kitchenRepository.getItem(itemId)) {
            is Result.Success -> {
                upsertItem(result.data)
                applyReconcile(listOf(result.data))
            }
            is Result.Failure -> {
                if (result.error is AppError.Server && result.error.httpCode == 404) {
                    items.update { list -> list.filterNot { it.id == itemId } }
                } else {
                    refresh(silent = true)
                }
            }
        }
    }

    private fun applyReconcile(serverItems: Collection<KitchenItem>) {
        val result = pendingOps.reconcileWithItems(serverItems)
        if (result.ambiguousItemIds.isNotEmpty()) {
            local.update {
                it.copy(
                    actionMessage = "Статус позиции изменился иначе, чем ожидала незавершённая операция. " +
                        "Pending сохранён, новую операцию не создаём. Требуется проверка: " +
                        result.ambiguousItemIds.joinToString(),
                )
            }
        }
    }

    private fun upsertItem(item: KitchenItem) {
        items.update { list ->
            val without = list.filterNot { it.id == item.id }
            (without + item).sortedWith(compareBy<KitchenItem> { it.createdAt }.thenBy { it.id })
        }
    }

    private fun toUi(item: KitchenItem, inFlight: Set<String>): KitchenItemUi {
        val pending = pendingOps.get(item.id)
        val actions = visibleActions(item, pending)
        val hint = when {
            pending?.idempotencyConflict == true ->
                "Конфликт идемпотентности — действия заблокированы"
            pending?.unknownResult == true ->
                "Результат предыдущего запроса неизвестен — доступен только повтор ${pending.targetStatus}"
            pending != null ->
                "Операция ${pending.targetStatus} в процессе"
            else -> null
        }
        return KitchenItemUi(
            item = item,
            waitingLabel = waitingLabel(item.createdAt),
            isUpdating = item.id in inFlight,
            unknownResult = pending?.unknownResult == true,
            idempotencyConflict = pending?.idempotencyConflict == true,
            pendingTarget = pending?.targetStatus,
            actions = actions,
            statusHint = hint,
        )
    }

    private fun visibleActions(
        item: KitchenItem,
        pending: PendingKitchenStatusOp?,
    ): List<KitchenItemStatus> {
        if (pending?.idempotencyConflict == true) return emptyList()
        if (pending != null) {
            // Only the original unfinished action may be retried / continued.
            return listOf(pending.targetStatus)
        }
        return KitchenStatusTransitions.actionsFor(item.status)
    }

    private fun waitingLabel(createdAt: String): String {
        return try {
            val created = Instant.parse(createdAt)
            val minutes = Duration.between(created, Instant.now()).toMinutes().coerceAtLeast(0)
            when {
                minutes < 1 -> "< 1 мин"
                minutes < 60 -> "$minutes мин"
                else -> "${minutes / 60} ч ${minutes % 60} мин"
            }
        } catch (_: Exception) {
            "—"
        }
    }

    private data class LocalSlice(
        val isLoading: Boolean = false,
        val errorMessage: String? = null,
        val actionMessage: String? = null,
        val lastUpdatedAt: String? = null,
        val restOnline: Boolean = true,
    )

    private data class BoardSlice(
        val itemList: List<KitchenItem>,
        val station: String,
        val local: LocalSlice,
        val inFlight: Set<String>,
    )
}
