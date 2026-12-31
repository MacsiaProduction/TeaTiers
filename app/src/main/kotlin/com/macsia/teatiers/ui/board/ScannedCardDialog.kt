package com.macsia.teatiers.ui.board

import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.macsia.teatiers.R
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.viewmodel.AddTeaForm
import com.macsia.teatiers.viewmodel.MaxScanPhotos
import com.macsia.teatiers.viewmodel.NameMaxLength
import com.macsia.teatiers.viewmodel.Reading
import com.macsia.teatiers.viewmodel.ScanBatch
import com.macsia.teatiers.viewmodel.ScanField
import com.macsia.teatiers.viewmodel.ScanUiState
import com.macsia.teatiers.viewmodel.ScannedCard
import com.macsia.teatiers.viewmodel.SourceTextMaxLength
import com.macsia.teatiers.viewmodel.card
import com.macsia.teatiers.viewmodel.isSearchableQuery

@Composable
internal fun ScannedCardDialog(
    review: ScanUiState.Review,
    form: AddTeaForm,
    batch: ScanBatch,
    onRetry: (Int) -> Unit,
    onEdit: (ScannedCard, String) -> Unit,
    onCancel: () -> Unit,
    onSearch: (String) -> Unit,
    onUseText: (String) -> Unit,
    onAddPhoto: ((ScannedCard, String) -> Unit)? = null,
    onConfirm: (ScannedCard, Boolean) -> Unit,
) {
    val card = review.card(form)
    fun change(value: ScannedCard) = onEdit(value, review.text)
    var showText by rememberSaveable { mutableStateOf(false) }
    val transcript = review.text
    val showOrigin = card.chinese || card.origin.isNotBlank() || ScanField.ORIGIN in card.conflicts
    val saveCard = card.withoutUncertainWeight()
    val valid = saveCard.ready && (batch.active == null || batch.photos.size == 1)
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
                    if (batch.active != null) {
                        Text(stringResource(R.string.scan_refining), style = MaterialTheme.typography.bodySmall)
                    }
                    if (batch.active == null && onAddPhoto != null && review.count + review.failed < MaxScanPhotos) {
                        TextButton(onClick = { onAddPhoto(card, transcript) }) {
                            Text(stringResource(R.string.scan_add_photo, review.count + review.failed, MaxScanPhotos))
                        }
                    }
                    if (review.failed > 0) {
                        Text(stringResource(R.string.scan_failed, review.failed), color = MaterialTheme.colorScheme.error)
                    }
                    batch.failed.filter { batch.active == null }.sorted().forEach { index ->
                        TextButton(onClick = { onRetry(index) }) { Text(stringResource(R.string.scan_retry, index + 1)) }
                    }
                    var preview by remember { mutableStateOf<Int?>(null) }
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        batch.photos.forEachIndexed { index, uri ->
                            TextButton(onClick = { preview = if (preview == index) null else index }) {
                                Column {
                                    LabelPhoto(uri, Modifier.widthIn(max = 92.dp).height(72.dp))
                                    Text(stringResource(R.string.scan_photo, index + 1))
                                }
                            }
                        }
                    }
                    preview?.let { batch.photos.getOrNull(it) }?.let {
                        LabelPhoto(it, Modifier.fillMaxWidth().height(270.dp))
                    }
                    if (batch.photos.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = card.keepPhotos, onCheckedChange = { change(card.copy(keepPhotos = it)) })
                            Text(stringResource(R.string.scan_keep))
                        }
                    }
                    card.conflicts.forEach { (field, options) ->
                        Text(stringResource(field.label), color = MaterialTheme.colorScheme.error)
                        options.forEach { reading ->
                            val source = if (reading.photo == 0) stringResource(R.string.scan_manual)
                                else stringResource(R.string.scan_photo, reading.photo)
                            val label = if (field == ScanField.TYPE) stringResource(TeaType.valueOf(reading.value).labelRes)
                                else reading.value
                            TextButton(onClick = { change(card.choose(field, reading)) }) {
                                Text(stringResource(R.string.scan_choice, source, label))
                            }
                        }
                        if (options.none { it.value == card.value(field) }) {
                            TextButton(onClick = { change(card.choose(field, Reading(card.value(field), 0))) }) {
                                Text(stringResource(R.string.scan_use_manual))
                            }
                        }
                    }
                    if (card.checkWeight && card.weight.isNotBlank() && ScanField.WEIGHT !in card.conflicts) {
                        Text(stringResource(R.string.scan_check_weight, card.weight), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { change(card.copy(checkWeight = false)) }) {
                            Text(stringResource(R.string.scan_confirm_weight))
                        }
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
                        onValueChange = { change(card.editTitle(it)) },
                        label = { Text(stringResource(if (card.chinese) R.string.field_name_zh else R.string.field_names_section)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (card.chinese) {
                        Field(R.string.field_name_ru, card.nameRu) { change(card.copy(nameRu = it)) }
                        Field(R.string.field_pinyin, card.pinyin) { change(card.copy(pinyin = it)) }
                    }
                    if (card.chinese || card.variety.isNotBlank() || ScanField.VARIETY in card.conflicts) {
                        Field(R.string.scan_variety, card.variety) { change(card.copy(variety = it.take(NameMaxLength))) }
                    }
                    if (showOrigin) {
                        Field(R.string.scan_production, card.origin) { change(card.copy(origin = it)) }
                        if (card.origin.isBlank() && card.suggestedOrigin.isNotBlank() && ScanField.ORIGIN !in review.cleared) {
                            Text(stringResource(R.string.scan_origin_hint, card.suggestedOrigin), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { change(card.copy(origin = card.suggestedOrigin)) }) {
                                Text(stringResource(R.string.scan_origin_accept))
                            }
                        } else if (card.chinese && card.origin.isBlank()) {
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
                                    change(if (card.chinese) card.copy(nameRu = suggestion.take(NameMaxLength))
                                    else card.editTitle(suggestion))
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
                                onClick = { change(card.copy(type = type)) },
                                label = { Text(stringResource(type.labelRes)) },
                            )
                        }
                    }
                    CardFields(
                        { Field(R.string.scan_brand, card.vendor) { change(card.copy(vendor = it)) } },
                        { Field(R.string.scan_weight, card.weight) { change(card.copy(weight = it)) } },
                    )
                    CardFields(
                        { Field(R.string.scan_bags, card.bags) { change(card.copy(bags = it)) } },
                        { Field(R.string.scan_dose, card.dose) { change(card.copy(dose = it)) } },
                    )
                    CardFields(
                        { Field(R.string.scan_temperature, card.temperature) { change(card.copy(temperature = it)) } },
                        { Field(R.string.scan_time, card.time) { change(card.copy(time = it)) } },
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
                            onValueChange = { onEdit(card, it.take(SourceTextMaxLength)) },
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
                    TextButton(onClick = { onConfirm(saveCard, false) }, modifier = Modifier.weight(1f), enabled = valid) {
                        Text(stringResource(R.string.scan_more))
                    }
                    Button(onClick = { onConfirm(saveCard, true) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp), enabled = valid) {
                        Text(stringResource(if (saveCard == card) R.string.scan_save else R.string.scan_save_without_weight))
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

@Composable
private fun LabelPhoto(uri: Uri, modifier: Modifier) {
    AsyncImage(model = uri, contentDescription = null, modifier = modifier)
}
