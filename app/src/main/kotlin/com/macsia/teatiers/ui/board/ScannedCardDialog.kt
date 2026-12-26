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
import com.macsia.teatiers.viewmodel.MaxScanPhotos
import com.macsia.teatiers.viewmodel.ScanUiState
import com.macsia.teatiers.viewmodel.ScannedCard
import com.macsia.teatiers.viewmodel.SourceTextMaxLength
import com.macsia.teatiers.viewmodel.TeaNames
import com.macsia.teatiers.viewmodel.card
import com.macsia.teatiers.viewmodel.isSearchableQuery

private val cardSaver = listSaver<ScannedCard, String>(
    save = {
        listOf(
            it.name, it.vendor, it.type.name, it.weight, it.bags, it.temperature, it.time, it.dose,
            it.chinese.toString(), it.nameRu, it.pinyin, it.origin, it.generated.ru, it.generated.pinyin,
            it.checkWeight.toString(), it.differences, it.conflictingType?.name.orEmpty(),
        )
    },
    restore = {
        ScannedCard(
            it[0], it[1], TeaType.valueOf(it[2]), it[3], it[4], it[5], it[6], it[7],
            it[8].toBoolean(), it[9], it[10], it[11], TeaNames(it[12], it[13]), it[14].toBoolean(), it[15],
            it[16].takeIf(String::isNotBlank)?.let(TeaType::valueOf),
        )
    },
)

@Composable
internal fun ScannedCardDialog(
    review: ScanUiState.Review,
    form: AddTeaForm,
    onCancel: () -> Unit,
    onSearch: (String) -> Unit,
    onUseText: (String) -> Unit,
    onAddPhoto: ((ScannedCard, String) -> Unit)? = null,
    onConfirm: (ScannedCard, Boolean) -> Unit,
) {
    var card by rememberSaveable(review.text, stateSaver = cardSaver) { mutableStateOf(review.card(form)) }
    var showText by rememberSaveable(review.text) { mutableStateOf(false) }
    var transcript by rememberSaveable(review.text) { mutableStateOf(review.text) }
    val showOrigin = remember(review) { card.chinese || form.origin.isBlank() && card.origin.isNotBlank() }
    val valid = card.ready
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
                    if (onAddPhoto != null && review.count < MaxScanPhotos) {
                        TextButton(onClick = { onAddPhoto(card, transcript) }) {
                            Text(stringResource(R.string.scan_add_photo, review.count, MaxScanPhotos))
                        }
                    }
                    if (review.failed > 0) {
                        Text(stringResource(R.string.scan_failed, review.failed), color = MaterialTheme.colorScheme.error)
                    }
                    card.conflictingType?.let { other ->
                        Text(
                            stringResource(R.string.scan_type_conflict, stringResource(other.labelRes)),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (card.differences.isNotEmpty()) {
                        Text(stringResource(R.string.scan_differences, card.differences), color = MaterialTheme.colorScheme.error)
                    }
                    if (card.checkWeight && card.weight.isNotBlank()) {
                        Text(stringResource(R.string.scan_check_weight, card.weight), color = MaterialTheme.colorScheme.error)
                    }
                    if (card.name.isBlank()) {
                        Text(
                            stringResource(R.string.scan_name_hint, review.text.take(160)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                        )
                    }
                    OutlinedTextField(
                        value = card.name,
                        onValueChange = { card = card.editTitle(it) },
                        label = { Text(stringResource(if (card.chinese) R.string.field_name_zh else R.string.field_names_section)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (card.chinese) {
                        Field(R.string.field_name_ru, card.nameRu) { card = card.copy(nameRu = it) }
                        Field(R.string.field_pinyin, card.pinyin) { card = card.copy(pinyin = it) }
                    }
                    if (showOrigin) {
                        Field(R.string.scan_production, card.origin) { card = card.copy(origin = it) }
                        if (card.chinese && card.origin.isBlank()) {
                            Text(stringResource(R.string.scan_origin_unknown), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { onSearch(card.name.trim()) }, enabled = isSearchableQuery(card.name.trim())) {
                            Text(stringResource(R.string.ocr_search))
                        }
                        review.suggestions.filter { !card.chinese || it.any { c -> c in 'А'..'я' } }.forEach { suggestion ->
                            FilterChip(
                                selected = (if (card.chinese) card.nameRu else card.name) == suggestion,
                                onClick = {
                                    card = if (card.chinese) card.copy(nameRu = suggestion.take(NameMaxLength))
                                    else card.editTitle(suggestion)
                                },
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
                if (card.conflictingType != null || card.differences.isNotEmpty() || card.checkWeight && card.weight.isNotBlank()) {
                    TextButton(onClick = { card = card.copy(checkWeight = false, differences = "", conflictingType = null) }) {
                        Text(stringResource(R.string.scan_checked))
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
