package com.macsia.teatiers.ui.board

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.macsia.teatiers.R
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.viewmodel.AddTeaForm
import com.macsia.teatiers.viewmodel.NameMaxLength
import com.macsia.teatiers.viewmodel.ScanUiState
import com.macsia.teatiers.viewmodel.ScannedCard
import com.macsia.teatiers.viewmodel.SourceTextMaxLength
import com.macsia.teatiers.viewmodel.card
import com.macsia.teatiers.viewmodel.isSearchableQuery

private val cardSaver = listSaver<ScannedCard, String>(
    save = { listOf(it.name, it.vendor, it.type.name, it.weight, it.bags, it.temperature, it.time, it.dose) },
    restore = { ScannedCard(it[0], it[1], TeaType.valueOf(it[2]), it[3], it[4], it[5], it[6], it[7]) },
)

@Composable
internal fun ScannedCardDialog(
    review: ScanUiState.Review,
    form: AddTeaForm,
    onCancel: () -> Unit,
    onSearch: (String) -> Unit,
    onUseText: (String) -> Unit,
    onConfirm: (ScannedCard, Boolean) -> Unit,
) {
    var card by rememberSaveable(review.text, stateSaver = cardSaver) { mutableStateOf(review.card(form)) }
    var showText by rememberSaveable(review.text) { mutableStateOf(false) }
    var transcript by rememberSaveable(review.text) { mutableStateOf(review.text) }
    val valid = card.name.isNotBlank()
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.imePadding().padding(12.dp).widthIn(max = 680.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.scan_card_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!valid) {
                        Text(
                            stringResource(R.string.scan_name_hint, review.text.take(160)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                        )
                    }
                    OutlinedTextField(
                        value = card.name,
                        onValueChange = { card = card.copy(name = it.take(NameMaxLength)) },
                        label = { Text(stringResource(R.string.field_names_section)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { onSearch(card.name.trim()) }, enabled = isSearchableQuery(card.name.trim())) {
                            Text(stringResource(R.string.ocr_search))
                        }
                        review.suggestions.forEach { suggestion ->
                            FilterChip(
                                selected = card.name == suggestion,
                                onClick = { card = card.copy(name = suggestion.take(NameMaxLength)) },
                                label = { Text(suggestion) },
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                    }
                    Text(stringResource(R.string.field_type), style = MaterialTheme.typography.labelLarge)
                    if (card.type == TeaType.BLACK) {
                        Text(stringResource(R.string.scan_black_hint), style = MaterialTheme.typography.bodySmall)
                    }
                    val types = remember { listOf(card.type) + TeaType.entries.filterNot { it == card.type } }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        types.forEach { type ->
                            FilterChip(
                                selected = card.type == type,
                                onClick = { card = card.copy(type = type) },
                                label = { Text(stringResource(type.labelRes)) },
                            )
                        }
                    }
                    CardFields(
                        { Field(R.string.scan_brand, card.vendor) { card = card.copy(vendor = it) } },
                        { Field(R.string.scan_weight, card.weight) { card = card.copy(weight = it) } },
                    )
                    CardFields(
                        { Field(R.string.scan_bags, card.bags) { card = card.copy(bags = it) } },
                        { Field(R.string.scan_dose, card.dose) { card = card.copy(dose = it) } },
                    )
                    CardFields(
                        { Field(R.string.scan_temperature, card.temperature) { card = card.copy(temperature = it) } },
                        { Field(R.string.scan_time, card.time) { card = card.copy(time = it) } },
                    )
                    Text(
                        stringResource(R.string.scan_notes_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = { showText = !showText }) {
                        Text(stringResource(if (showText) R.string.scan_hide_text else R.string.scan_show_text))
                    }
                    if (showText) {
                        OutlinedTextField(
                            value = transcript,
                            onValueChange = { transcript = it.take(SourceTextMaxLength) },
                            label = { Text(stringResource(R.string.ocr_review_title)) },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 5,
                        )
                        TextButton(onClick = { onUseText(transcript) }, enabled = transcript.isNotBlank()) {
                            Text(stringResource(R.string.ocr_use))
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = { onConfirm(card, false) }, modifier = Modifier.weight(1f), enabled = valid) {
                        Text(stringResource(R.string.scan_more))
                    }
                    Button(onClick = { onConfirm(card, true) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), enabled = valid) {
                        Text(stringResource(R.string.scan_save))
                    }
                }
            }
        }
    }
}

@Composable
private fun CardFields(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 380.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { first(); second() }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) { first() }
                Column(Modifier.weight(1f)) { second() }
            }
        }
    }
}

@Composable
private fun Field(label: Int, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.take(NameMaxLength)) },
        label = { Text(stringResource(label)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
