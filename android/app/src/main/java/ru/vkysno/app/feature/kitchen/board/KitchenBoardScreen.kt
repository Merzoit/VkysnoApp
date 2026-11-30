package ru.vkysno.app.feature.kitchen.board

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.vkysno.app.data.remote.kitchen.KitchenWsState
import ru.vkysno.app.domain.model.KitchenItemStatus

@Composable
fun KitchenBoardScreen(
    onBack: () -> Unit,
    viewModel: KitchenBoardViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF1A1A1A))
            .padding(16.dp),
    ) {
        HeaderBar(
            station = state.stationCode,
            wsState = state.wsState,
            restOnline = state.restOnline,
            lastUpdatedAt = state.lastUpdatedAt,
            onRefresh = { viewModel.refresh() },
            onBack = onBack,
            isLoading = state.isLoading,
        )

        when {
            state.accessDeniedMessage != null -> {
                Text(
                    state.accessDeniedMessage!!,
                    color = Color(0xFFFF8A80),
                    fontSize = 20.sp,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
            state.isLoading &&
                state.newItems.isEmpty() &&
                state.preparingItems.isEmpty() &&
                state.readyItems.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            else -> {
                state.errorMessage?.let {
                    Text(
                        it,
                        color = Color(0xFFFF8A80),
                        fontSize = 18.sp,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
                state.actionMessage?.let {
                    Text(
                        it,
                        color = Color(0xFFFFCC80),
                        fontSize = 16.sp,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }

                val emptyActive = state.newItems.isEmpty() &&
                    state.preparingItems.isEmpty() &&
                    state.readyItems.isEmpty()
                if (emptyActive) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Нет активных позиций", color = Color.White, fontSize = 28.sp)
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        StatusColumn(
                            title = "Новые",
                            color = Color(0xFF1565C0),
                            items = state.newItems,
                            modifier = Modifier.weight(1f),
                            onAction = viewModel::changeStatus,
                        )
                        StatusColumn(
                            title = "Готовятся",
                            color = Color(0xFFEF6C00),
                            items = state.preparingItems,
                            modifier = Modifier.weight(1f),
                            onAction = viewModel::changeStatus,
                        )
                        StatusColumn(
                            title = "Готовые",
                            color = Color(0xFF2E7D32),
                            items = state.readyItems,
                            modifier = Modifier.weight(1f),
                            onAction = viewModel::changeStatus,
                        )
                    }
                }

                if (state.cancelledItems.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Отменённые",
                        color = Color(0xFFBDBDBD),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(state.cancelledItems, key = { it.item.id }) { ui ->
                            Text(
                                "№${ui.item.orderNumber} · ${ui.item.productName} × ${ui.item.quantity}",
                                color = Color(0xFF9E9E9E),
                                fontSize = 16.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderBar(
    station: String,
    wsState: KitchenWsState,
    restOnline: Boolean,
    lastUpdatedAt: String?,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    isLoading: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "Кухня · $station",
                color = Color.White,
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "REST: ${if (restOnline) "OK" else "ошибка"} · WS: ${wsLabel(wsState)}" +
                    (lastUpdatedAt?.let { " · обновлено $it" } ?: ""),
                color = Color(0xFFBDBDBD),
                fontSize = 14.sp,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.width(28.dp).height(28.dp))
            }
            Button(onClick = onRefresh) { Text("Обновить", fontSize = 18.sp) }
            TextButton(onClick = onBack) { Text("Назад", color = Color.White) }
        }
    }
}

private fun wsLabel(state: KitchenWsState): String = when (state) {
    KitchenWsState.Connected -> "подключён"
    KitchenWsState.Connecting -> "подключение…"
    KitchenWsState.Disconnected -> "отключён"
    KitchenWsState.Failed -> "недоступен"
}

@Composable
private fun StatusColumn(
    title: String,
    color: Color,
    items: List<KitchenItemUi>,
    modifier: Modifier = Modifier,
    onAction: (String, KitchenItemStatus) -> Unit,
) {
    Column(modifier = modifier.fillMaxHeight()) {
        Surface(color = color, modifier = Modifier.fillMaxWidth()) {
            Text(
                "$title (${items.size})",
                modifier = Modifier.padding(12.dp),
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF262626))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(items, key = { it.item.id }) { ui ->
                KitchenItemCard(ui = ui, onAction = onAction)
            }
        }
    }
}

@Composable
private fun KitchenItemCard(
    ui: KitchenItemUi,
    onAction: (String, KitchenItemStatus) -> Unit,
) {
    val item = ui.item
    Surface(
        color = Color(0xFF333333),
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Заказ № ${item.orderNumber}",
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(item.productName, color = Color.White, fontSize = 24.sp)
            Text("× ${item.quantity}", color = Color(0xFFE0E0E0), fontSize = 22.sp)
            if (item.stationCode.isNotBlank()) {
                Text(
                    "Станция: ${item.stationCode}",
                    color = Color(0xFF80CBC4),
                    fontSize = 16.sp,
                )
            }
            if (item.comment.isNotBlank()) {
                Text("Комментарий: ${item.comment}", color = Color(0xFFFFF59D), fontSize = 18.sp)
            }
            Text("Ожидание: ${ui.waitingLabel}", color = Color(0xFFB3E5FC), fontSize = 18.sp)
            Text(
                "Сервер: ${ui.serverStatus}" +
                    (ui.localDesiredStatus?.let { " · локально: $it" } ?: ""),
                color = Color(0xFFBDBDBD),
                fontSize = 16.sp,
            )
            ui.statusHint?.let { hint ->
                Text(
                    hint,
                    color = if (ui.idempotencyConflict) Color(0xFFFF8A80) else Color(0xFFFFCC80),
                    fontSize = 14.sp,
                )
            }
            if (ui.unknownResult) {
                Text(
                    "Повтор отправит прежний operation_id и payload",
                    color = Color(0xFFFFCC80),
                    fontSize = 14.sp,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ui.actions.forEach { action ->
                    val isRetry = ui.unknownResult && action == ui.pendingTarget
                    val label = when {
                        isRetry && action == KitchenItemStatus.PREPARING -> "Повторить: Готовить"
                        isRetry && action == KitchenItemStatus.READY -> "Повторить: Готово"
                        isRetry && action == KitchenItemStatus.CANCELLED -> "Повторить: Отмена"
                        action == KitchenItemStatus.PREPARING -> "Готовить"
                        action == KitchenItemStatus.READY -> "Готово"
                        action == KitchenItemStatus.CANCELLED -> "Отмена"
                        else -> action.name
                    }
                    val colors = when (action) {
                        KitchenItemStatus.CANCELLED -> ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFC62828),
                        )
                        KitchenItemStatus.READY -> ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2E7D32),
                        )
                        else -> ButtonDefaults.buttonColors(containerColor = Color(0xFFEF6C00))
                    }
                    Button(
                        onClick = { onAction(item.id, action) },
                        enabled = !ui.isUpdating && !ui.idempotencyConflict,
                        colors = colors,
                        modifier = Modifier.height(56.dp),
                    ) {
                        Text(if (ui.isUpdating) "…" else label, fontSize = 18.sp)
                    }
                }
            }
            if (ui.actions.isEmpty()) {
                OutlinedButton(onClick = {}, enabled = false) {
                    Text(
                        if (ui.idempotencyConflict) "Действия заблокированы" else "Конечный статус",
                        color = Color(0xFF9E9E9E),
                    )
                }
            }
        }
    }
}
