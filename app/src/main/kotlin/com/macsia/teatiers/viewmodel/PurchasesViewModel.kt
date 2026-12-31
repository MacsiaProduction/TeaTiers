package com.macsia.teatiers.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.macsia.teatiers.data.backup.ScheduledBackups
import com.macsia.teatiers.data.repository.TeaBoardRepository
import com.macsia.teatiers.domain.model.OzonProduct
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.sharedOzon
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import javax.inject.Inject

@HiltViewModel
class PurchasesViewModel @Inject constructor(
    private val repository: TeaBoardRepository,
    private val backups: ScheduledBackups,
    private val saved: SavedStateHandle,
) : ViewModel() {
    private val snapshot = MutableStateFlow<List<OzonProduct>>(emptyList())
    val boards = repository.boards
    val collection = repository.allTeas.catch { failed = true }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val pending = combine(snapshot, collection, backups.settings) { rows, teas, settings ->
        if (!settings.connected) return@combine emptyList()
        val seen = teas.mapNotNull { it.receiptKey }.toSet()
        rows.filterNot { it.key in seen }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    var shared by mutableStateOf(saved.get<String>("ozon")?.let { Json.decodeFromString<OzonProduct>(it) })
        private set
    var invalid by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var offline by mutableStateOf(false)
        private set
    private var loading = false
    var reviewing by mutableStateOf(false)
        private set

    fun review(open: Boolean) {
        reviewing = open
        failed = false
    }

    fun receive(text: String) {
        if (busy) return
        shared = sharedOzon(text)
        invalid = shared == null
        saved["ozon"] = shared?.let { Json.encodeToString(OzonProduct.serializer(), it) }
    }

    fun closeShare() {
        saved.remove<String>("ozon")
        shared = null
        invalid = false
        failed = false
    }

    fun refresh() {
        if (loading || busy || reviewing) return
        loading = true
        viewModelScope.launch {
            try {
                val products = backups.purchases()
                if (reviewing || busy) return@launch
                snapshot.value = products
                offline = false
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (reviewing || busy) return@launch
                snapshot.value = emptyList()
                offline = true
            } finally {
                loading = false
            }
        }
    }

    fun decide(row: OzonProduct, board: String?, tea: Tea?) {
        if (busy) return
        val fromShare = shared == row
        if (!fromShare && row !in pending.value) return
        busy = true
        failed = false
        viewModelScope.launch {
            try {
                if (tea != null) {
                    checkNotNull(repository.addTea(checkNotNull(board), tea, null, forceNew = true))
                }
                if (fromShare) {
                    closeShare()
                } else {
                    if (tea == null) backups.dismissProduct(row.key)
                    snapshot.value = snapshot.value - row
                    if (snapshot.value.isEmpty()) reviewing = false
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failed = true
            } finally {
                busy = false
            }
        }
    }
}
