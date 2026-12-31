package com.macsia.teatiers.ui.board

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.macsia.teatiers.R
import com.macsia.teatiers.domain.model.packHistory
import com.macsia.teatiers.domain.model.averageRating
import com.macsia.teatiers.domain.model.Inventory
import com.macsia.teatiers.domain.model.editPurchase
import com.macsia.teatiers.domain.model.latestRecipe
import com.macsia.teatiers.domain.model.Tasting
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaStatus
import com.macsia.teatiers.domain.model.parseUnits
import com.macsia.teatiers.domain.model.units
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.os.SystemClock
import androidx.compose.ui.platform.LocalContext
import com.macsia.teatiers.domain.model.labelRecipe
import com.macsia.teatiers.domain.model.brewSeconds
import java.util.Calendar
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun TeaJournal(
    tea: Tea,
    saveStock: suspend (String, Inventory) -> Unit,
    saveTasting: suspend (String, Tasting, Boolean) -> Unit,
    removeTasting: suspend (String, String) -> Unit,
    startBrewing: Boolean = false,
    onRepurchase: () -> Unit = {},
) {
    var stockOpen by rememberSaveable(tea.id) { mutableStateOf(false) }
    var editing by rememberSaveable(tea.id) { mutableStateOf<String?>(if (startBrewing) "" else null) }
    var expanded by rememberSaveable(tea.id) { mutableStateOf(false) }
    val stock = tea.inventory
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.stock_title), style = MaterialTheme.typography.titleMedium)
        if (stock != Inventory()) {
            StockSummary(stock)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = { stockOpen = true }) {
                Text(stringResource(if (stock == Inventory()) R.string.stock_set else R.string.stock_edit))
            }
            TextButton(onClick = onRepurchase) { Text(stringResource(R.string.buy_again)) }
        }
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        Text(stringResource(R.string.journal_title, tea.tastings.size), style = MaterialTheme.typography.titleMedium)
        if (tea.tastings.isEmpty()) {
            Text(stringResource(R.string.journal_empty), style = MaterialTheme.typography.bodyMedium)
        }
        Button(onClick = { editing = "" }) { Text(stringResource(R.string.journal_add)) }
        for (entry in if (expanded) tea.tastings else tea.tastings.take(3)) {
            OutlinedCard(onClick = { editing = entry.id }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(tastingDate(entry.tastedAt), style = MaterialTheme.typography.labelLarge)
                        Text(stringResource(R.string.journal_short, entry.rating), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    if (entry.brewing.isNotBlank()) Text(entry.brewing, style = MaterialTheme.typography.bodySmall)
                    if (entry.note.isNotBlank()) Text(entry.note)
                }
            }
        }
        if (tea.tastings.size > 3) TextButton(onClick = { expanded = !expanded }) {
            Text(stringResource(if (expanded) R.string.journal_less else R.string.journal_more))
        }
    }
    if (stockOpen) StockEditor(stock, { stockOpen = false }) { saveStock(tea.id, it) }
    editing?.let { id ->
        val entry = tea.tastings.find { it.id == id }
        if (id.isEmpty() || entry != null) key(id) {
            TastingEditor(entry, { editing = null }, { removeTasting(tea.id, id) },
                tea.latestRecipe(), tea.labelRecipe()) { tasting ->
                saveTasting(tea.id, tasting, entry != null)
            }
        }
    }
}

internal fun tastingDate(time: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

@Composable
private fun StockSummary(stock: Inventory) {
    val parts = listOfNotNull(
        stock.status?.let { stringResource(it.label) },
        stock.initialMg?.let { stringResource(R.string.stock_pack, it.units(3)) },
    )
    if (parts.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        parts.forEach { Text(it) }
    }
    stock.paidKopecks?.let { Text(stringResource(R.string.stock_paid, it.units(2))) }
    stock.per100g?.let { Text(stringResource(R.string.stock_unit, it.units(2)), color = MaterialTheme.colorScheme.primary) }
}

@Composable
internal fun StockEditor(stock: Inventory, close: () -> Unit, newPack: Boolean = false, save: suspend (Inventory) -> Unit) {
    var status by rememberSaveable { mutableStateOf(stock.status) }
    var initial by rememberSaveable { mutableStateOf(stock.initialMg?.units(3).orEmpty()) }
    var paid by rememberSaveable { mutableStateOf(stock.paidKopecks?.units(2).orEmpty()) }
    val value = runCatching {
        stock.editPurchase(status, parseUnits(initial, 3), parseUnits(paid, 2))
    }.getOrNull()
    val changed = status != stock.status || initial != stock.initialMg?.units(3).orEmpty() ||
        paid != stock.paidKopecks?.units(2).orEmpty()
    JournalDialog(if (newPack) R.string.buy_again else R.string.stock_title, value != null, close,
        { save(requireNotNull(value)) }, dirty = changed) {
        if (newPack) Text(stringResource(R.string.pack_help))
        if (!newPack) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TeaStatus.entries.forEach { option ->
                FilterChip(selected = status == option, onClick = {
                    status = if (option == status) null else option
                }, label = { Text(stringResource(option.label)) })
            }
        }
        AmountField(initial, R.string.stock_initial) { initial = it }
        AmountField(paid, R.string.stock_price) { paid = it }
        if (value == null) {
            Text(stringResource(when (status) {
                TeaStatus.WANTED -> R.string.stock_wanted_error
                else -> R.string.stock_invalid
            }), color = MaterialTheme.colorScheme.error)
        }
        value?.per100g?.let { Text(stringResource(R.string.stock_unit, it.units(2))) }
    }
}

@Composable
private fun AmountField(text: String, label: Int, update: (String) -> Unit) {
    OutlinedTextField(text, { if (it.length <= 16) update(it) }, label = { Text(stringResource(label)) },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun TastingEditor(
    entry: Tasting?,
    close: () -> Unit,
    remove: suspend () -> Unit,
    previousRecipe: String? = null,
    labelRecipe: String? = null,
    save: suspend (Tasting) -> Unit,
) {
    var selectedTime by rememberSaveable { mutableStateOf(entry?.tastedAt) }
    val future = selectedTime?.let { it > System.currentTimeMillis() && it != entry?.tastedAt } == true
    var stars by rememberSaveable { mutableIntStateOf(entry?.rating ?: 0) }
    var brewing by rememberSaveable { mutableStateOf(entry?.brewing.orEmpty()) }
    var note by rememberSaveable { mutableStateOf(entry?.note.orEmpty()) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    if (deleting) {
        JournalDialog(R.string.journal_delete, true, { deleting = false }, { remove(); close() }, R.string.action_delete) {
            Text(stringResource(R.string.journal_delete_hint))
        }
        return
    }
    val dirty = selectedTime != entry?.tastedAt || stars != (entry?.rating ?: 0) || brewing != entry?.brewing.orEmpty() ||
        note != entry?.note.orEmpty()
    JournalDialog(if (entry == null) R.string.journal_add else R.string.journal_edit, stars > 0 && !future, close, {
        save(Tasting(entry?.id ?: UUID.randomUUID().toString(), selectedTime ?: System.currentTimeMillis(),
            stars, brewing.trim(), note.trim()))
    }, dirty = dirty) {

        Text(stringResource(R.string.journal_rating))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            for (i in 1..5) {
                FilledIconToggleButton(
                    checked = stars == i, onCheckedChange = { stars = i },
                    modifier = Modifier.size(48.dp),
                ) { Text(i.toString()) }
            }
        }
        OutlinedTextField(brewing, { if (it.length <= 400) brewing = it },
            label = { Text(stringResource(R.string.journal_brewing)) }, modifier = Modifier.fillMaxWidth())
        if (entry == null && !previousRecipe.isNullOrBlank() && brewing.isEmpty()) {
            TextButton(onClick = { brewing = previousRecipe }) { Text(stringResource(R.string.journal_repeat)) }
        }
        if (entry == null && !labelRecipe.isNullOrBlank() && brewing.isEmpty() && labelRecipe != previousRecipe) {
            TextButton(onClick = { brewing = labelRecipe }) { Text(stringResource(R.string.brew_label)) }
        }
        if (entry == null) BrewTimer(brewing)
        OutlinedTextField(note, { if (it.length <= 4000) note = it }, minLines = 3, maxLines = 7,
            label = { Text(stringResource(R.string.journal_note)) }, modifier = Modifier.fillMaxWidth())
        TastingDate(selectedTime ?: System.currentTimeMillis()) { selectedTime = it }
        if (future) Text(stringResource(R.string.brew_future), color = MaterialTheme.colorScheme.error)
        if (entry != null) TextButton(onClick = { deleting = true }) {
            Text(stringResource(R.string.journal_delete_action), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun JournalDialog(
    title: Int, valid: Boolean, close: () -> Unit, action: suspend () -> Unit,
    confirm: Int = R.string.action_save, dirty: Boolean = false, content: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    val dismiss: () -> Unit = { if (!busy) { if (dirty) confirmDiscard = true else close() } }
    if (confirmDiscard) {
        DiscardChangesDialog({ confirmDiscard = false }, close)
        return
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column {
                if (failed) Text(stringResource(R.string.journal_failed), color = MaterialTheme.colorScheme.error)
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    content()
                }
            }
        },
        confirmButton = {
            Button(enabled = valid && !busy, onClick = {
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            action()
                            close()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failed = true
                        } finally {
                            busy = false
                        }
                    }
                }
            }) { Text(stringResource(confirm)) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = dismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun TastingDate(time: Long, update: (Long) -> Unit) {
    val context = LocalContext.current
    TextButton(onClick = {
        val calendar = Calendar.getInstance().apply { timeInMillis = time }
        DatePickerDialog(context, { _, year, month, day ->
            TimePickerDialog(context, { _, hour, minute ->
                calendar.set(year, month, day, hour, minute, 0)
                calendar.set(Calendar.MILLISECOND, 0)
                update(calendar.timeInMillis)
            }, calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), true).show()
        }, calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH), calendar.get(Calendar.DAY_OF_MONTH)).apply {
            datePicker.maxDate = System.currentTimeMillis()
        }.show()
    }) { Text(stringResource(R.string.brew_date, tastingDate(time))) }
}

@Composable
private fun BrewTimer(recipe: String) {
    var custom by rememberSaveable { mutableStateOf<String?>(null) }
    val seconds = custom?.toIntOrNull() ?: if (custom == null) brewSeconds(recipe) ?: 180 else 0
    var end by rememberSaveable { mutableLongStateOf(0) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(end) {
        while (now < end) {
            now = SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(250)
        }
    }
    val running = end > now
    val left = if (running) ((end - now + 999) / 1000).toInt() else seconds
    if (end > 0 && !running) Text(stringResource(R.string.brew_ready), color = MaterialTheme.colorScheme.primary)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(custom ?: seconds.toString(), { input ->
            if (input.length <= 4 && input.all { it in '0'..'9' }) custom = input
        }, label = { Text(stringResource(R.string.brew_time)) }, enabled = !running,
            modifier = Modifier.width(128.dp), singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        OutlinedButton(enabled = running || seconds in 1..3600, onClick = {
            now = SystemClock.elapsedRealtime()
            end = if (running) 0 else now + seconds * 1000L
        }) {
            val clock = "${left / 60}:${(left % 60).toString().padStart(2, '0')}"
            Text(stringResource(if (running) R.string.brew_stop else R.string.brew_start, clock))
        }
    }
    if (seconds !in 1..3600) Text(stringResource(R.string.brew_range), color = MaterialTheme.colorScheme.error)
    else Text(stringResource(R.string.brew_timer_hint), style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun PackHistory(tea: Tea, collection: List<Tea>, reorder: (Tea) -> Unit, open: (String) -> Unit) {
    val packs = remember(tea, collection) { tea.packHistory(collection) }
    var expanded by rememberSaveable(tea.id) { mutableStateOf(false) }
    FilterChip(selected = tea.buyAgain, onClick = { reorder(tea) },
        label = { Text(stringResource(R.string.reorder)) })
    if (packs.size < 2) return
    TextButton(onClick = { expanded = !expanded }) {
        Text(stringResource(if (expanded) R.string.pack_collapse else R.string.pack_history, packs.size))
    }
    if (expanded) packs.forEach { pack ->
        val date = pack.createdAtEpochMs?.let(::tastingDate)
        val info = listOfNotNull(
            if (pack.id == tea.id) stringResource(R.string.pack_current) else null,
            date, pack.inventory.paidKopecks?.let { stringResource(R.string.pack_paid, it.units(2)) },
            pack.averageRating()?.let { stringResource(R.string.pack_rating, it) },
            if (pack.buyAgain) stringResource(R.string.reorder) else null,
        ).joinToString(" · ")
        OutlinedCard(onClick = { open(pack.id) }, enabled = pack.id != tea.id, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text(pack.displayName)
                if (info.isNotBlank()) Text(info, style = MaterialTheme.typography.bodyMedium)
                pack.tastings.firstOrNull { it.note.isNotBlank() }?.let { Text(it.note, maxLines = 2) }
            }
        }
    }
}
