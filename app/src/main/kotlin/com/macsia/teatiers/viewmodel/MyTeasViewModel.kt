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
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Backs the cross-board "my teas" view (decisions.md #27): a searchable, type-filterable list of
 * every user-tea. Read-only — tapping a row opens the shared tea detail, which owns edit/delete.
 */
@HiltViewModel
class MyTeasViewModel @Inject constructor(
    repository: TeaBoardRepository,
) : ViewModel() {

    private data class Selection(val type: TeaType? = null, val unplaced: Boolean = false)

    private val query = MutableStateFlow("")
    private val filter = MutableStateFlow(Selection())
    private val sort = MutableStateFlow(MyTeasSortOption.NAME)

    fun setQuery(value: String) {
        query.value = value
    }

    /** Tapping the active chip clears the filter; tapping another switches to it. */
    fun toggleType(type: TeaType) {
        filter.value = if (filter.value.type == type) Selection() else Selection(type)
    }

    fun toggleUnplaced() {
        filter.value = Selection(unplaced = !filter.value.unplaced)
    }

    /** The All chip clears both the type and the unplaced selection. */
    fun clearTypeFilter() {
        filter.value = Selection()
    }

    /** Switches the ordering (UX-F-2). */
    fun setSort(option: MyTeasSortOption) {
        sort.value = option
    }

    // Debounce the expensive query match, but keep the input field responsive on each keystroke.
    @OptIn(FlowPreview::class)
    private val filtered = combine(
        repository.allTeas,
        repository.boards,
        query.debounce { q -> if (q.isEmpty()) 0L else CATALOG_SEARCH_DEBOUNCE_MS },
        filter,
        sort,
    ) { teas, boards, q, selection, sortOption ->
        val counts = placementCounts(boards)
        val types = teas.mapTo(mutableSetOf()) { it.type }
        val hasUnplaced = teas.any { it.id !in counts }
        val matches = filterMyTeas(teas, q, null, sortOption)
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
            collectionEmpty = teas.isEmpty(),
            loading = false,
        )
    }

    // Emit selection and rows from the same snapshot to avoid mixing different filter states.
    val state: StateFlow<MyTeasUiState> = combine(query, filtered) { q, f ->
        f.copy(query = q)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MyTeasUiState())
}
