package com.macsia.teatiers.ui.board

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macsia.teatiers.R
import com.macsia.teatiers.viewmodel.journalMatches
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.ui.components.EnrichmentStatus
import com.macsia.teatiers.ui.components.LiquorSwatch
import com.macsia.teatiers.ui.components.TooltipIconButton
import com.macsia.teatiers.ui.components.TypeChip
import com.macsia.teatiers.viewmodel.MyTeasSortOption
import com.macsia.teatiers.viewmodel.MyTeasUiState
import com.macsia.teatiers.viewmodel.MyTeasViewModel

private val ThumbSize = 44.dp

/**
 * Cross-board "my teas" view (decisions.md #27): a searchable, type-filterable list of every
 * user-tea. Read-only — tapping a row opens the shared tea detail, which owns edit/delete.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyTeasScreen(
    onBack: () -> Unit,
    onOpenTea: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: MyTeasViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val failed by viewModel.teasFailed.collectAsStateWithLifecycle()
    val boardsFailed by viewModel.boardsFailed.collectAsStateWithLifecycle()
    var statistics by rememberSaveable { mutableStateOf(false) }
    if (statistics) StatisticsDialog(state.stats, { statistics = false }) { viewModel.showGroup(it) }
    var sortMenuExpanded by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.my_teas_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.a11y_back),
                        )
                    }
                },
                actions = {
                    if (!state.collectionEmpty) TextButton(onClick = { statistics = true }) {
                        Text(stringResource(R.string.stats_action))
                    }
                    // ponytail: material-icons-core has no Sort glyph and pulling in the much larger
                    // -extended artifact for one icon isn't worth it; List reads close enough. R4-JRN-1:
                    // a tooltip surfaces "Сортировка" on long-press/hover so this List glyph isn't
                    // confused with the same glyph used for "Каталог" on the Boards screen.
                    TooltipIconButton(
                        label = stringResource(R.string.a11y_my_teas_sort),
                        icon = Icons.AutoMirrored.Filled.List,
                        onClick = { sortMenuExpanded = true },
                    )
                    DropdownMenu(expanded = sortMenuExpanded, onDismissRequest = { sortMenuExpanded = false }) {
                        for (option in MyTeasSortOption.entries) {
                            val label = when (option) {
                                MyTeasSortOption.NAME -> R.string.my_teas_sort_name
                                MyTeasSortOption.TYPE -> R.string.my_teas_sort_type
                                MyTeasSortOption.CREATED -> R.string.my_teas_sort_created
                                MyTeasSortOption.RATING -> R.string.sort_rating
                                MyTeasSortOption.LAST_TASTED -> R.string.sort_tasted
                                MyTeasSortOption.PRICE -> R.string.sort_price
                            }
                            SortMenuItem(stringResource(label), state.sort == option) {
                                viewModel.setSort(option)
                                sortMenuExpanded = false
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            if (failed || boardsFailed) ReadFailure(viewModel::retryReads)
            if (!failed || !state.collectionEmpty) CollectionList(
                onFilters = viewModel::setFilters, reset = viewModel::resetSearch,
                state = state, onQuery = viewModel::setQuery, onAll = viewModel::clearTypeFilter,
                onType = viewModel::toggleType, onUnplaced = viewModel::toggleUnplaced, onOpenTea = onOpenTea,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
internal fun ReadFailure(retry: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(16.dp)) {
        Text(stringResource(R.string.collection_read_error), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = retry) { Text(stringResource(R.string.collection_retry)) }
    }
}

@Composable
internal fun TeaSearchField(query: String, onQuery: (String) -> Unit, hint: String, modifier: Modifier = Modifier) {
    val focusManager = LocalFocusManager.current
    OutlinedTextField(
        value = query,
        onValueChange = onQuery,
        label = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        // Search is live; the IME action just collapses the keyboard off the list (audit).
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQuery("") }) {
                    Icon(
                        Icons.Filled.Clear,
                        contentDescription = stringResource(R.string.a11y_search_clear),
                    )
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
internal fun CollectionList(
    state: MyTeasUiState,
    onQuery: (String) -> Unit,
    onAll: () -> Unit,
    onType: (TeaType) -> Unit,
    onUnplaced: () -> Unit,
    onOpenTea: (String) -> Unit,
    modifier: Modifier = Modifier,
    onFilters: (com.macsia.teatiers.viewmodel.TeaFilters) -> Unit = {},
    reset: () -> Unit = { onAll(); onQuery("") },
) {
    val listState = rememberLazyListState()
    var previousSort by rememberSaveable { mutableStateOf(state.sort) }
    LaunchedEffect(state.sort) {
        if (previousSort != state.sort && state.items.isNotEmpty()) listState.scrollToItem(0)
        previousSort = state.sort
    }
    var showFilters by rememberSaveable { mutableStateOf(false) }
    if (showFilters) CollectionFilters(state.filters, { showFilters = false }, onFilters)
    Column(modifier) {
        if (!state.collectionEmpty) TeaSearchField(state.query, onQuery, stringResource(R.string.my_teas_search_hint))
        if (!state.collectionEmpty) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = state.filters.count > 0,
                    onClick = { showFilters = true },
                    label = { Text(if (state.filters.count == 0) stringResource(R.string.filter_action)
                        else stringResource(R.string.filter_active, state.filters.count)) },
                )
                CountChip(R.string.my_teas_filter_all, state.totalCount, state.typeFilter == null && !state.unplacedOnly, onAll)
                state.unplacedCount?.let {
                    CountChip(R.string.my_teas_no_board, it, state.unplacedOnly, onUnplaced)
                }
                state.typeCounts.forEach { (type, count) ->
                    CountChip(type.labelRes, count, state.typeFilter == type) { onType(type) }
                }
            }
        }

        if (state.filters.count > 0) ActiveFilters(state.filters, onFilters)
        when {
            // UX3-P2-3: spinner until Room's first read lands, so a cold start doesn't flash the
            // "no teas yet" empty state (which is indistinguishable from a real empty collection).
            state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            state.collectionEmpty -> EmptyMyTeas(
                title = stringResource(R.string.my_teas_empty_title),
                hint = stringResource(R.string.my_teas_empty_hint),
            )
            state.items.isEmpty() -> EmptyMyTeas(
                title = stringResource(R.string.my_teas_none_found),
                hint = null,
                reset = reset,
            )
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(state.items, key = { it.tea.id }) { item ->
                    MyTeaRow(
                        tea = item.tea,
                        query = state.query,
                        sort = state.sort,
                        boardText = if (item.boardCount > 0) {
                            boardQuantity(R.plurals.my_tea_board_count, item.boardCount, item.boardCount)
                        } else {
                            stringResource(R.string.my_teas_no_board)
                        },
                        onClick = { onOpenTea(item.tea.id) },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }
}

@Composable
private fun CountChip(label: Int, count: Int, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(stringResource(R.string.my_teas_count, stringResource(label), count)) },
    )
}

/** One radio-style row in the sort dropdown (UX-F-2). */
@Composable
private fun SortMenuItem(label: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { RadioButton(selected = selected, onClick = null) },
        onClick = onClick,
    )
}

@Composable
internal fun MyTeaRow(
    tea: Tea,
    boardText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    query: String = "",
    sort: MyTeasSortOption = MyTeasSortOption.NAME,
) {
    val hits = remember(tea, query) { tea.journalMatches(query) }
    var reading by rememberSaveable(tea.id, query) { mutableStateOf(false) }
    if (reading && hits.isNotEmpty()) AlertDialog(
        onDismissRequest = { reading = false },
        title = { Text(tea.displayName) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(hits) { hit ->
                    val entry = hit.entry
                    if (entry == null) {
                        Text(stringResource(R.string.detail_notes_title), style = MaterialTheme.typography.titleSmall)
                        Text(hit.full)
                    } else {
                        Text(tastingDate(entry.tastedAt), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.journal_short, entry.rating), color = MaterialTheme.colorScheme.primary)
                        if (entry.brewing.isNotBlank()) Text(entry.brewing)
                        if (entry.note.isNotBlank()) Text(entry.note)
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = { reading = false; onClick() }) { Text(stringResource(R.string.open_sample)) } },
        dismissButton = { TextButton(onClick = { reading = false }) { Text(stringResource(R.string.stats_close)) } },
    )
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        // Merge into one TalkBack node so the whole row reads as a single button (name, type, count).
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) { role = Role.Button },
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            TeaThumb(uri = tea.photos.firstOrNull()?.uri, fallbackType = tea.type)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = tea.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (tea.secondaryName.isNotEmpty()) {
                    Text(
                        text = tea.secondaryName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (tea.sampleIdentity.isNotBlank()) {
                    Text(tea.sampleIdentity, style = MaterialTheme.typography.bodySmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                hits.firstOrNull()?.let { hit ->
                    Text(stringResource(R.string.journal_excerpt, hit.excerpt), style = MaterialTheme.typography.bodyMedium,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { reading = true }) {
                        Text(stringResource(R.string.journal_read, hits.size))
                    }
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    TypeChip(type = tea.type)
                    Text(
                        text = boardText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                InventoryLine(tea, sort)
                // Display-only enrichment state (UX3-P1-4): My Teas showed nothing for an in-flight /
                // failed resolve. Retry lives on the detail screen (this row is one merged TalkBack
                // button, so a nested retry control here would break that), reached by tapping through.
                EnrichmentStatus(state = tea.enrichmentState, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

@Composable
internal fun TeaThumb(uri: String?, fallbackType: TeaType) {
    if (uri == null) {
        LiquorSwatch(type = fallbackType, size = ThumbSize)
    } else {
        Box(
            modifier = Modifier
                .size(ThumbSize)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            // Shared loader: gets the broken-image fallback for a revoked/deleted file (audit #6).
            PhotoImage(uri = uri, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun EmptyMyTeas(title: String, hint: String?, reset: (() -> Unit)? = null) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (reset != null) TextButton(onClick = reset) { Text(stringResource(R.string.my_teas_reset)) }
        if (hint != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}
