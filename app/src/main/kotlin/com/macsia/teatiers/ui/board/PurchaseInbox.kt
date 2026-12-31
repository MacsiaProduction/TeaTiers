package com.macsia.teatiers.ui.board

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macsia.teatiers.R
import com.macsia.teatiers.domain.model.*
import com.macsia.teatiers.viewmodel.NameMaxLength
import com.macsia.teatiers.viewmodel.PurchasesViewModel

@Composable
internal fun SharedPurchase(model: PurchasesViewModel) {
    if (model.invalid) {
        AlertDialog(onDismissRequest = model::closeShare,
            text = { Text(stringResource(R.string.ozon_invalid)) },
            confirmButton = { TextButton(onClick = model::closeShare) { Text(stringResource(android.R.string.ok)) } })
    }
    model.shared?.let { ReviewProduct(model, it, true, model::closeShare) }
}

@Composable
internal fun PurchaseInbox(model: PurchasesViewModel = hiltViewModel()) {
    val rows by model.pending.collectAsStateWithLifecycle()
    val reviewing = model.reviewing
    LaunchedEffect(rows, reviewing) {
        if (reviewing && rows.isEmpty()) model.review(false)
    }
    if (model.offline) {
        TextButton(onClick = model::refresh) { Text(stringResource(R.string.ozon_retry)) }
    } else if (rows.isNotEmpty()) {
        FilledTonalButton(onClick = { model.review(true) }) {
            Text(stringResource(R.string.ozon_pending, rows.size))
        }
        if (reviewing && model.shared == null) {
            ReviewProduct(model, rows.first(), false) { model.review(false) }
        }
    }
}

@Composable
private fun ReviewProduct(model: PurchasesViewModel, row: OzonProduct, shared: Boolean, close: () -> Unit) {
    val teas by model.collection.collectAsStateWithLifecycle()
    val boards by model.boards.collectAsStateWithLifecycle()
    key(row, shared) {
        PurchaseDialog(row, shared, boards, teas, model.busy, model.failed, close) { board, tea ->
            model.decide(row, board, tea)
        }
    }
}

@Composable
internal fun PurchaseDialog(
    row: OzonProduct, shared: Boolean, boards: List<Board>, teas: List<Tea>, busy: Boolean, failed: Boolean,
    close: () -> Unit, decide: (String?, Tea?) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(row.title) }
    var type by rememberSaveable { mutableStateOf(TeaType.OTHER) }
    var target by rememberSaveable { mutableStateOf(boards.singleOrNull()?.id) }
    var repeat by rememberSaveable { mutableStateOf(false) }
    var prior by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val board = boards.singleOrNull() ?: boards.find { it.id == target }
    val previous = if (repeat) teas.find { it.id == prior } else null
    val matches = remember(row, teas) {
        teas.filter { tea ->
            tea.receiptKey == row.key || (row.link != null && tea.purchaseLocations.any { it is PurchaseLocation.Marketplace && it.url == row.link }) ||
                tea.displayName.equals(row.title, ignoreCase = true)
        }
    }
    val known = shared && matches.any { it.receiptKey == row.key || (row.link != null && it.purchaseLocations.any { location -> location is PurchaseLocation.Marketplace && location.url == row.link }) }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(stringResource(R.string.ozon_shared)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (boards.isEmpty()) Text(stringResource(R.string.ozon_first))
                if (!shared) Text(stringResource(R.string.ozon_hint), style = MaterialTheme.typography.bodySmall)
                row.link?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (matches.isNotEmpty()) Text(stringResource(R.string.ozon_same), color = MaterialTheme.colorScheme.primary)
                if (teas.isNotEmpty()) FilterChip(selected = repeat, onClick = { repeat = !repeat },
                    label = { Text(stringResource(R.string.ozon_more)) })
                if (repeat) {
                    Text(row.title)
                    Text(stringResource(R.string.ozon_match_hint))
                    OutlinedTextField(query, { query = it.take(NameMaxLength); prior = null },
                        singleLine = true, label = { Text(stringResource(R.string.ozon_name)) })
                    (matches + teas).distinctBy { it.id }.filter {
                        it.displayName.contains(query.trim(), ignoreCase = true)
                    }.take(8).forEach { tea ->
                        FilterChip(selected = prior == tea.id, onClick = { prior = tea.id }, label = {
                            Text(listOf(tea.displayName, tea.sampleIdentity).filter { it.isNotBlank() }.joinToString(" · "))
                        })
                    }
                } else {
                    OutlinedTextField(name, { name = it.take(NameMaxLength) }, label = {
                        Text(stringResource(R.string.ozon_name))
                    })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TeaType.entries.forEach { option ->
                            FilterChip(selected = type == option, onClick = { type = option },
                                label = { Text(stringResource(option.labelRes)) })
                        }
                    }
                }
                if (boards.size > 1) {
                    Text(stringResource(R.string.ozon_choose))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        boards.forEach { candidate ->
                            FilterChip(selected = candidate.id == target, onClick = { target = candidate.id },
                                label = { Text(candidate.name) })
                        }
                    }
                }
                if (!shared && teas.isNotEmpty()) {
                    TextButton(onClick = { decide(null, null) }, enabled = !busy) {
                        Text(stringResource(R.string.ozon_match))
                    }
                }
                if (failed) Text(stringResource(R.string.error_generic), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(enabled = !busy && board != null && (if (repeat) previous != null else !known && name.isNotBlank()),
                onClick = { decide(board?.id, row.sample(name, type, previous, shared && matches.any { it.receiptKey == row.key })) }) {
                Text(stringResource(R.string.ozon_add))
            }
        },
        dismissButton = {
            if (!shared) TextButton(onClick = { decide(null, null) }, enabled = !busy) {
                Text(stringResource(R.string.ozon_skip))
            }
            TextButton(onClick = close, enabled = !busy) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
