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
import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.data.remote.kitchen.KitchenRealtimeEvent
import ru.vkysno.app.data.remote.kitchen.KitchenWebSocketClient
import ru.vkysno.app.data.remote.kitchen.KitchenWsState
import ru.vkysno.app.domain.kitchen.KitchenAccess
import ru.vkysno.app.domain.kitchen.KitchenUpdateItemStatusUseCase
import ru.vkysno.app.domain.kitchen.KitchenUpdateResult
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.KitchenStatusTransitions
import ru.vkysno.app.domain.model.PendingKitchenStatusOp
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.KitchenRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.kitchen.KitchenOutboxState
import ru.vkysno.app.feature.kitchen.KitchenSyncUiKind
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
    val syncKind: KitchenSyncUiKind = KitchenSyncUiKind.Synced,
    /** Server-confirmed status (never optimistic). */
    val serverStatus: KitchenItemStatus = KitchenItemStatus.NEW,
    val localDesiredStatus: KitchenItemStatus? = null,
)

@HiltViewModel
class KitchenBoardViewModel @Inject constructor(
    private val kitchenRepository: KitchenRepository,
    private val updateStatusUseCase: KitchenUpdateItemStatusUseCase,
    private val kitchenItemDao: KitchenItemDao,
    private val outboxState: KitchenOutboxState,
    private val deviceRepository: DeviceRepository,
    private val webSocketClient: KitchenWebSocketClient,
) : ViewModel() {

    private val items = MutableStateFlow<List<KitchenItem>>(emptyList())
    private val stationCode = MutableStateFlow("")
    private val local = MutableStateFlow(LocalSlice(isLoading = true))
    private val inFlightIds = MutableStateFlow<Set<String>>(emptySet())
    private val pendingById = MutableStateFlow<Map<String, PendingKitchenStatusOp>>(emptyMap())
    private val syncById = MutableStateFlow<Map<String, KitchenSyncUiKind>>(emptyMap())
    private val desiredById = MutableStateFlow<Map<String, KitchenItemStatus?>>(emptyMap())
    private val inFlightGuard = ConcurrentHashMap.newKeySet<String>()

    val state: StateFlow<KitchenBoardUiState> = combine(
        combine(items, stationCode, local, inFlightIds) { itemList, station, loc, inFlight ->
            BoardSlice(itemList, station, loc, inFlight)
        },
        combine(pendingById, syncById, desiredById) { p, s, d -> Triple(p, s, d) },
        webSocketClient.state,
        deviceRepository.registeredDevice,
    ) { board, pendingTriple, ws, device ->
        val (pendingMap, syncMap, desiredMap) = pendingTriple
        val accessDenied = when {
            !KitchenAccess.canOpenKitchenUi(device) -> KitchenAccess.denialMessage(device)
            else -> null
        }
        val uiItems = board.itemList.map { toUi(it, board.inFlight, pendingMap, syncMap, desiredMap) }
        // Columns use server-confirmed status only (desired shown via badges).
        KitchenBoardUiState(
            stationCode = board.station.ifBlank { KitchenAccess.stationCode(device).orEmpty() },
            newItems = uiItems.filter { it.serverStatus == KitchenItemStatus.NEW },
            preparingItems = uiItems.filter { it.serverStatus == KitchenItemStatus.PREPARING },
            readyItems = uiItems.filter { it.serverStatus == KitchenItemStatus.READY },
            cancelledItems = uiItems.filter { it.serverStatus == KitchenItemStatus.CANCELLED },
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
                    reloadPendingOverlays(result.data.items.map { it.id })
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
                    // Offline: try station cache (repo may already have returned Success via fallback).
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
                val cached = kitchenItemDao.getById(itemId)
                val current = items.value.firstOrNull { it.id == itemId }
                if (cached == null && current == null) {
                    local.update {
                        it.copy(actionMessage = "Позиция ещё не в локальном кеше — обновите доску")
                    }
                    refreshItem(itemId)
                    return@launch
                }
                val serverStatus = KitchenItemStatus.parse(cached?.serverStatus ?: current!!.status.name)
                    ?: current!!.status
                val desired = cached?.localDesiredStatus?.let { KitchenItemStatus.parse(it) }
                val effective = desired ?: serverStatus
                if (!KitchenStatusTransitions.canTransition(effective, target) &&
                    effective != target
                ) {
                    local.update {
                        it.copy(actionMessage = "Переход $effective → $target недопустим")
                    }
                    return@launch
                }

                when (val outcome = updateStatusUseCase.execute(itemId, target)) {
                    is KitchenUpdateResult.Confirmed -> {
                        upsertItem(outcome.item)
                        reloadPendingOverlays(listOf(itemId))
                        local.update {
                            it.copy(
                                actionMessage = null,
                                lastUpdatedAt = Instant.now().toString(),
                                restOnline = true,
                            )
                        }
                    }
                    is KitchenUpdateResult.AwaitingSync -> {
                        upsertItem(outcome.item)
                        reloadPendingOverlays(listOf(itemId))
                        local.update {
                            it.copy(
                                actionMessage = "Действие сохранено локально, ожидает синхронизации " +
                                    "(${outcome.targetStatus}).",
                                restOnline = false,
                            )
                        }
                    }
                    is KitchenUpdateResult.UnknownResult -> {
                        upsertItem(outcome.item)
                        reloadPendingOverlays(listOf(itemId))
                        local.update {
                            it.copy(
                                actionMessage = "Результат смены статуса неизвестен. " +
                                    "Повторите то же действие — operation_id не изменится.",
                                restOnline = false,
                            )
                        }
                    }
                    is KitchenUpdateResult.Conflict -> {
                        upsertItem(outcome.item)
                        reloadPendingOverlays(listOf(itemId))
                        local.update {
                            it.copy(actionMessage = outcome.message)
                        }
                    }
                    is KitchenUpdateResult.Failed -> {
                        reloadPendingOverlays(listOf(itemId))
                        local.update {
                            it.copy(actionMessage = "Статус не изменён: ${outcome.error.toUserMessage()}")
                        }
                    }
                }
            } finally {
                inFlightGuard.remove(itemId)
                inFlightIds.update { it - itemId }
            }
        }
    }

    private suspend fun reloadPendingOverlays(itemIds: Collection<String>) {
        val pending = mutableMapOf<String, PendingKitchenStatusOp>()
        val sync = mutableMapOf<String, KitchenSyncUiKind>()
        val desired = mutableMapOf<String, KitchenItemStatus?>()
        for (id in itemIds) {
            outboxState.pendingForItem(id)?.let { pending[id] = it }
            sync[id] = outboxState.syncLabel(id)
            desired[id] = kitchenItemDao.getById(id)?.localDesiredStatus
                ?.let { KitchenItemStatus.parse(it) }
        }
        // Merge into existing maps for other items.
        pendingById.update { old -> old.filterKeys { it !in itemIds } + pending }
        syncById.update { old -> old.filterKeys { it !in itemIds } + sync }
        desiredById.update { old -> old.filterKeys { it !in itemIds } + desired }
    }

    private suspend fun refreshItem(itemId: String) {
        when (val result = kitchenRepository.getItem(itemId)) {
            is Result.Success -> {
                upsertItem(result.data)
                reloadPendingOverlays(listOf(itemId))
            }
            is Result.Failure -> {
                if (result.error is ru.vkysno.app.domain.model.AppError.Server &&
                    result.error.httpCode == 404
                ) {
                    items.update { list -> list.filterNot { it.id == itemId } }
                } else {
                    refresh(silent = true)
                }
            }
        }
    }

    private fun upsertItem(item: KitchenItem) {
        items.update { list ->
            val without = list.filterNot { it.id == item.id }
            (without + item).sortedWith(compareBy<KitchenItem> { it.createdAt }.thenBy { it.id })
        }
    }

    private fun toUi(
        item: KitchenItem,
        inFlight: Set<String>,
        pendingMap: Map<String, PendingKitchenStatusOp>,
        syncMap: Map<String, KitchenSyncUiKind>,
        desiredMap: Map<String, KitchenItemStatus?>,
    ): KitchenItemUi {
        val pending = pendingMap[item.id]
        val syncKind = syncMap[item.id] ?: KitchenSyncUiKind.Synced
        val desired = desiredMap[item.id]
        val effectiveForActions = desired ?: item.status
        val actions = visibleActions(effectiveForActions, pending)
        val hint = when (syncKind) {
            KitchenSyncUiKind.Conflict ->
                "Конфликт синхронизации — действия заблокированы до разбора"
            KitchenSyncUiKind.UnknownResult ->
                "Результат предыдущего запроса неизвестен — доступен только повтор ${pending?.targetStatus}"
            KitchenSyncUiKind.AwaitingSend ->
                "Ожидает отправки: ${desired ?: pending?.targetStatus}"
            KitchenSyncUiKind.Sending ->
                "Отправляется…"
            KitchenSyncUiKind.FailedFinal ->
                "Окончательная ошибка операции"
            KitchenSyncUiKind.Synced -> null
        }
        return KitchenItemUi(
            item = item,
            waitingLabel = waitingLabel(item.createdAt),
            isUpdating = item.id in inFlight,
            unknownResult = syncKind == KitchenSyncUiKind.UnknownResult,
            idempotencyConflict = syncKind == KitchenSyncUiKind.Conflict,
            pendingTarget = pending?.targetStatus ?: desired,
            actions = actions,
            statusHint = hint,
            syncKind = syncKind,
            serverStatus = item.status,
            localDesiredStatus = desired,
        )
    }

    private fun visibleActions(
        effectiveStatus: KitchenItemStatus,
        pending: PendingKitchenStatusOp?,
    ): List<KitchenItemStatus> {
        if (pending?.idempotencyConflict == true) return emptyList()
        if (pending != null &&
            (pending.unknownResult || pending.idempotencyConflict)
        ) {
            return listOf(pending.targetStatus)
        }
        // Allow next transition from desired tip (offline chain) or server status.
        return KitchenStatusTransitions.actionsFor(effectiveStatus)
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
