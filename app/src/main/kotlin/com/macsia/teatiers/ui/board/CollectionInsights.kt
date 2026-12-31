package com.macsia.teatiers.ui.board

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import com.macsia.teatiers.viewmodel.CollectionSlice
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.macsia.teatiers.R
import com.macsia.teatiers.domain.model.FlavorDimension
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaStatus
import com.macsia.teatiers.domain.model.averageRating
import com.macsia.teatiers.domain.model.units
import com.macsia.teatiers.viewmodel.CollectionStats
import com.macsia.teatiers.viewmodel.MyTeasSortOption
import com.macsia.teatiers.viewmodel.TeaFilters
import com.macsia.teatiers.viewmodel.TastingFilter
import java.text.NumberFormat
import java.util.Date
import kotlin.math.roundToInt

@Composable
internal fun InventoryLine(tea: Tea, sort: MyTeasSortOption, showStatus: Boolean = true) {
    val items = listOfNotNull(
        if (showStatus) tea.inventory.status?.let { stringResource(it.label) } else null,
        tea.averageRating()?.let {
            val score = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }.format(it)
            stringResource(R.string.journal_average, score)
        },
        if (sort == MyTeasSortOption.PRICE) tea.inventory.per100g?.let {
            stringResource(R.string.stock_unit, it.units(2))
        } else null,
        if (sort == MyTeasSortOption.LAST_TASTED) tea.tastings.maxOfOrNull { it.tastedAt }?.let {
            java.text.DateFormat.getDateInstance().format(Date(it))
        } else null,
    )
    if (items.isNotEmpty()) FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
    }
}

@Composable
internal fun StatsBody(stats: CollectionStats, select: (TeaFilters) -> Unit = {}) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        Text(stringResource(R.string.stats_samples, stats.size), style = MaterialTheme.typography.titleMedium)
        for (status in TeaStatus.entries + null) {
            val count = stats.statusCounts[status] ?: continue
            val label = stringResource(status?.label ?: R.string.stats_unknown)
            StatLink(stringResource(R.string.my_teas_count, label, count)) {
                select(if (status == null) TeaFilters(slice = CollectionSlice.UNTAGGED) else TeaFilters(status))
            }
        }
        HorizontalDivider()
        stats.paidKopecks?.let {
            StatLink(stringResource(R.string.stats_paid, it.units(2), stats.priced, stats.size)) {
                select(TeaFilters(slice = CollectionSlice.PRICED))
            }
        }
        StatLink(stringResource(R.string.stats_tastings, stats.sessions, stats.rated)) {
            select(TeaFilters(tasting = TastingFilter.RATED))
        }
        HorizontalDivider()
        Text(stringResource(R.string.stats_tastes), style = MaterialTheme.typography.titleMedium)
        if (stats.favoriteFlavors.isEmpty()) Text(stringResource(R.string.stats_empty))
        else {
            Text(stringResource(R.string.stats_flavor_help), style = MaterialTheme.typography.bodyMedium)
            stats.favoriteFlavors.forEach { (axis, count) ->
                val measured = stats.measured.getValue(axis)
                StatLink(stringResource(R.string.stats_flavor, stringResource(axis.labelRes), count, measured)) {
                    select(TeaFilters(ranges = mapOf(axis to 3..5), tasting = TastingFilter.FAVORITES))
                }
                LinearProgressIndicator(progress = { count.toFloat() / measured }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun StatLink(label: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
    }
}

@Composable
internal fun StatisticsDialog(stats: CollectionStats, close: () -> Unit, select: (TeaFilters) -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.stats_heading)) },
        text = { StatsBody(stats) { select(it); close() } },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.stats_close)) } },
    )
}

internal val FilterSaver = listSaver<TeaFilters, String>(
    save = { filters ->
        listOf(filters.status?.name.orEmpty(), filters.tasting?.name.orEmpty(), filters.slice?.name.orEmpty()) +
            filters.ranges.flatMap { (axis, range) -> listOf(axis.name, range.first.toString(), range.last.toString()) }
    },
    restore = { parts ->
        TeaFilters(
            status = TeaStatus.entries.find { it.name == parts[0] },
            tasting = TastingFilter.entries.find { it.name == parts[1] },
            slice = CollectionSlice.entries.find { it.name == parts[2] },
            ranges = parts.drop(3).chunked(3).associate { (name, min, max) ->
                FlavorDimension.valueOf(name) to min.toInt()..max.toInt()
            },
        )
    },
)

@Composable
internal fun CollectionFilters(current: TeaFilters, close: () -> Unit, apply: (TeaFilters) -> Unit) {
    var draft by rememberSaveable(stateSaver = FilterSaver) { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.filter_heading)) },
        text = { FilterBody(draft) { draft = it } },
        dismissButton = {
            TextButton(onClick = { apply(TeaFilters()); close() }) { Text(stringResource(R.string.filter_clear)) }
        },
        confirmButton = {
            Button(onClick = { apply(draft); close() }) { Text(stringResource(R.string.filter_apply)) }
        },
    )
}

@Composable
internal fun FilterBody(filters: TeaFilters, update: (TeaFilters) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.stock_status), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TeaStatus.entries.forEach { status ->
                FilterChip(selected = status == filters.status, onClick = {
                    update(filters.copy(status = status.takeUnless { it == filters.status }))
                }, label = { Text(stringResource(status.label)) })
            }
        }
        Text(stringResource(R.string.filter_journal), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (option in TastingFilter.entries) {
                FilterChip(selected = filters.tasting == option, onClick = {
                    update(filters.copy(tasting = option.takeUnless { it == filters.tasting }))
                }, label = { Text(stringResource(option.label)) })
            }
        }
        if (filters.tasting == TastingFilter.FAVORITES) {
            Text(stringResource(R.string.journal_average_hint), style = MaterialTheme.typography.bodySmall)
        }
        Text(stringResource(R.string.filter_axis), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.filter_info), style = MaterialTheme.typography.bodySmall)
        filters.ranges.forEach { (axis, range) ->
            key(axis) {
                Text(stringResource(R.string.filter_range, stringResource(axis.labelRes), range.first, range.last))
                RangeSlider(
                    value = range.first.toFloat()..range.last.toFloat(),
                    onValueChange = { value ->
                        val newRange = value.start.roundToInt()..value.endInclusive.roundToInt()
                        update(filters.copy(ranges = filters.ranges + (axis to newRange)))
                    },
                    valueRange = 0f..5f, steps = 4,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FlavorDimension.entries.forEach { axis ->
                val selected = axis in filters.ranges
                FilterChip(selected = selected, onClick = {
                    update(filters.copy(ranges = if (selected) filters.ranges - axis else filters.ranges + (axis to 3..5)))
                }, label = { Text(stringResource(axis.labelRes)) })
            }
        }
    }
}

private val TastingFilter.label get() = when (this) {
    TastingFilter.REORDER -> R.string.reorder
    TastingFilter.RATED -> R.string.stats_rated
    TastingFilter.UNRATED -> R.string.journal_unrated
    TastingFilter.FAVORITES -> R.string.journal_favorites
}

@Composable
internal fun ActiveFilters(filters: TeaFilters, update: (TeaFilters) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        filters.slice?.let { slice ->
            val label = when (slice) {
                CollectionSlice.PRICED -> R.string.stats_priced
                CollectionSlice.UNTAGGED -> R.string.stats_unknown
            }
            RemoveFilter(stringResource(label)) { update(filters.copy(slice = null)) }
        }
        filters.status?.let { status ->
            RemoveFilter(stringResource(status.label)) { update(filters.copy(status = null)) }
        }
        filters.tasting?.let { tasting ->
            RemoveFilter(stringResource(tasting.label)) { update(filters.copy(tasting = null)) }
        }
        filters.ranges.forEach { (axis, range) ->
            RemoveFilter(stringResource(R.string.filter_range, stringResource(axis.labelRes), range.first, range.last)) {
                update(filters.copy(ranges = filters.ranges - axis))
            }
        }
    }
}

@Composable
private fun RemoveFilter(label: String, remove: () -> Unit) {
    val description = stringResource(R.string.filter_remove, label)
    InputChip(
        selected = true, onClick = remove, label = { Text(label) },
        trailingIcon = { Icon(Icons.Filled.Clear, contentDescription = null, modifier = Modifier.size(18.dp)) },
        modifier = Modifier.semantics { contentDescription = description },
    )
}
