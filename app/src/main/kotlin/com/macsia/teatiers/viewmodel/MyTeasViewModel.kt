package com.macsia.teatiers.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.macsia.teatiers.data.repository.TeaBoardRepository
import com.macsia.teatiers.domain.model.TeaType
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.shareIn
import javax.inject.Inject

/**
 * Backs the cross-board "my teas" view (decisions.md #27): a searchable, type-filterable list of
 * every user-tea. Read-only — tapping a row opens the shared tea detail, which owns edit/delete.
 */
@HiltViewModel
class MyTeasViewModel @Inject constructor(
    private val repository: TeaBoardRepository,
) : ViewModel() {

    val teasFailed get() = repository.teasFailed
    val boardsFailed get() = repository.boardsFailed
    fun retryReads() = repository.retryReads()

    fun showGroup(group: TeaFilters, order: MyTeasSortOption = MyTeasSortOption.NAME) {
        query.value = ""
        filter.value = Selection(filters = group)
        sort.value = order
    }

    // The home screen and My Teas share the same Room subscription during navigation.
    private val samples = repository.allTeas.map { it to summarize(it) }
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)
    val today = samples.map { dailySelection(it.first) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DailySelection())

    private data class Selection(
        val type: TeaType? = null,
        val unplaced: Boolean = false,
        val filters: TeaFilters = TeaFilters(),
    )

    private val query = MutableStateFlow("")
    private val filter = MutableStateFlow(Selection())
    private val sort = MutableStateFlow(MyTeasSortOption.NAME)

    fun setQuery(value: String) {
        query.value = value
    }

    /** Tapping the active chip clears the filter; tapping another switches to it. */
    fun toggleType(type: TeaType) {
        filter.value = filter.value.copy(type = type.takeUnless { filter.value.type == it }, unplaced = false)
    }

    fun toggleUnplaced() {
        filter.value = filter.value.copy(type = null, unplaced = !filter.value.unplaced)
    }

    /** The All chip clears both the type and the unplaced selection. */
    fun clearTypeFilter() {
        filter.value = Selection(filters = filter.value.filters)
    }

    fun setFilters(filters: TeaFilters) {
        filter.value = filter.value.copy(filters = filters)
    }

    fun resetSearch() {
        query.value = ""
        filter.value = Selection()
    }

    /** Switches the ordering (UX-F-2). */
    fun setSort(option: MyTeasSortOption) {
        sort.value = option
    }

    // Debounce the expensive query match, but keep the input field responsive on each keystroke.
    @OptIn(FlowPreview::class)
    private val filtered = combine(
        samples,
        repository.boards,
        query.debounce { q -> if (q.isEmpty()) 0L else CATALOG_SEARCH_DEBOUNCE_MS },
        filter,
        sort,
    ) { (teas, stats), boards, q, selection, sortOption ->
        val counts = placementCounts(boards)
        val types = teas.mapTo(mutableSetOf()) { it.type }
        val hasUnplaced = teas.any { it.id !in counts }
        val matches = filterMyTeas(teas.filter(selection.filters::matches), q, null, sortOption)
        val byType = matches.groupingBy { it.type }.eachCount()
        MyTeasUiState(
            typeFilter = selection.type,
            unplacedOnly = selection.unplaced,
            sort = sortOption,
            items = matches.filter {
                (!selection.unplaced || it.id !in counts) && (selection.type == null || it.type == selection.type)
            }.map { MyTeaItem(it, counts[it.id] ?: 0) },
            typeCounts = TeaType.entries.filter { candidate ->
                candidate == selection.type || candidate in types
            }.associateWith { byType[it] ?: 0 },
            unplacedCount = if (hasUnplaced || selection.unplaced) matches.count { it.id !in counts } else null,
            totalCount = matches.size,
            stats = stats,
            filters = selection.filters,
            collectionEmpty = teas.isEmpty(),
            loading = false,
        )
    }

    // Emit selection and rows from the same snapshot to avoid mixing different filter states.
    val state: StateFlow<MyTeasUiState> = combine(query, filtered) { q, f ->
        f.copy(query = q)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MyTeasUiState())
}
