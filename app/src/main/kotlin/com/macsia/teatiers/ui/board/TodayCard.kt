package com.macsia.teatiers.ui.board

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.macsia.teatiers.R
import com.macsia.teatiers.domain.model.TeaStatus
import com.macsia.teatiers.ui.components.BoardChoice
import com.macsia.teatiers.ui.components.BoardPickerDialog
import com.macsia.teatiers.viewmodel.*

@Composable
internal fun TodayCard(
    today: DailySelection,
    boards: List<BoardSummary>,
    openTea: (String, Boolean) -> Unit,
    addTea: (String) -> Unit,
    show: (TeaFilters, MyTeasSortOption) -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf<TastingFilter?>(null) }
    var pick by rememberSaveable { mutableStateOf<String?>(null) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var filtersOpen by rememberSaveable { mutableStateOf(false) }
    if (filtersOpen) CollectionFilters(
        TeaFilters(tasting = mode, status = TeaStatus.AVAILABLE), { filtersOpen = false },
    ) { show(it, MyTeasSortOption.NAME) }
    val options = remember(today, mode) {
        today.options(mode).sortedByDescending { it.id in today.similar }
    }
    val tea = options.find { it.id == pick } ?: options.firstOrNull()
    if (choosing) BoardPickerDialog(
        title = stringResource(R.string.pack_where),
        boards = boards.map { BoardChoice(it.id, it.name) },
        emptyText = stringResource(R.string.detail_add_to_board_empty),
        onPick = { choosing = false; addTea(it) }, onDismiss = { choosing = false },
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (boards.isNotEmpty()) FilledTonalButton(onClick = {
                if (boards.size == 1) addTea(boards.first().id) else choosing = true
            }) { Text(stringResource(R.string.daily_add)) }
            TextButton(onClick = { show(TeaFilters(), MyTeasSortOption.CREATED) }) {
                Text(stringResource(R.string.my_teas_count, stringResource(R.string.my_teas_title), today.size))
            }
        }
        if (today.size == 0) return@Column
        if (today.ready.isEmpty()) {
            Text(stringResource(R.string.daily_empty), style = MaterialTheme.typography.bodyMedium)
        } else {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.daily_heading), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.daily_summary, today.ready.size, today.untried),
                        style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(TastingFilter.UNRATED, TastingFilter.FAVORITES).forEach { option ->
                            FilterChip(selected = mode == option, onClick = {
                                mode = option.takeUnless { option == mode }
                                pick = null
                            }, label = { Text(stringResource(if (option == TastingFilter.UNRATED)
                                R.string.daily_try else R.string.daily_favorite)) })
                        }
                    }
                    if (tea == null) Text(stringResource(R.string.daily_none)) else {
                        TextButton(onClick = { openTea(tea.id, false) }) {
                            TeaThumb(tea.photos.firstOrNull()?.uri, tea.type)
                            Spacer(Modifier.width(10.dp))
                            Text(tea.displayName, style = MaterialTheme.typography.titleLarge)
                        }
                        today.similar[tea.id]?.let {
                            Text(stringResource(R.string.daily_similar, it.displayName), style = MaterialTheme.typography.bodyMedium)
                        }
                        if (tea.sampleIdentity.isNotBlank()) Text(tea.sampleIdentity, style = MaterialTheme.typography.bodySmall)
                        if (tea.tastings.isNotEmpty()) InventoryLine(tea, MyTeasSortOption.LAST_TASTED, showStatus = false)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { openTea(tea.id, true) }) { Text(stringResource(R.string.quick_brew)) }
                            if (options.size > 1) TextButton(onClick = {
                                pick = options.filterNot { it.id == tea.id }.random().id
                            }) { Text(stringResource(R.string.daily_next)) }
                        }
                    }
                }
            }
        }
        if (today.ready.isNotEmpty()) TextButton(onClick = { filtersOpen = true }) {
            Text(stringResource(R.string.daily_find))
        }
        if (today.recent.isNotEmpty()) {
            Text(stringResource(R.string.daily_new), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                today.recent.forEach { recent ->
                    SuggestionChip(onClick = { openTea(recent.id, false) }, label = {
                        Text(recent.displayName, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    })
                }
            }
        }
    }
}
