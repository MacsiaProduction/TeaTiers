package com.macsia.teatiers.viewmodel

import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.macsia.teatiers.R
import com.macsia.teatiers.data.backup.AccessDenied
import com.macsia.teatiers.data.backup.BackupConflict
import com.macsia.teatiers.data.backup.CollectionCounts
import com.macsia.teatiers.data.backup.SnapshotInfo
import com.macsia.teatiers.data.backup.BackupArchive
import com.macsia.teatiers.data.backup.BackupManager
import com.macsia.teatiers.data.backup.BackupResult
import com.macsia.teatiers.data.backup.EmptyCollection
import com.macsia.teatiers.data.backup.MissingBackup
import com.macsia.teatiers.data.backup.ScheduledBackups
import com.macsia.teatiers.data.repository.TeaEnrichmentManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * Drives export/import (decisions.md #26). The screen owns the SAF launchers and passes the picked
 * [Uri]s here; this VM runs the I/O off the main thread and reports back via one-shot [events]
 * (a snackbar message, or a request for the screen to fire the share sheet).
 */
sealed interface BackupEvent {
    data class Message(@StringRes val res: Int) : BackupEvent
    data class Share(val uri: Uri) : BackupEvent
}

@HiltViewModel
class BackupViewModel @Inject constructor(
    private val backupManager: BackupManager,
    private val enrichmentManager: TeaEnrichmentManager,
    private val scheduled: ScheduledBackups,
) : ViewModel() {

    val settings get() = scheduled.settings

    private val _counts = MutableStateFlow<CollectionCounts?>(null)
    val counts = _counts.asStateFlow()
    private val _history = MutableStateFlow<List<SnapshotInfo>?>(null)
    val history = _history.asStateFlow()

    fun refreshHistory() = guardedBusy {
        _history.value = null
        try {
            _counts.value = backupManager.collectionCounts()
            _history.value = scheduled.history()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            channel.trySend(BackupEvent.Message(if (e is AccessDenied) R.string.backup_access_denied else R.string.backup_operation_failed))
        }
    }

    fun toggleAuto(enabled: Boolean) = operation {
        scheduled.setAutomatic(enabled)
        if (enabled) R.string.backup_auto_on else R.string.backup_auto_off
    }

    fun activate(code: String) = operation {
        scheduled.activate(code)
        R.string.backup_connected
    }

    fun disconnect() = operation {
        scheduled.disconnect()
        _history.value = null
        R.string.backup_disconnected
    }

    fun saveNow(confirmedHead: String?) = operation {
        scheduled.save(background = false, confirmedHead = confirmedHead)
        _history.value = null
        R.string.backup_export_done
    }

    fun restoreServer(version: SnapshotInfo) = operation {
        val result = scheduled.restore(version)
        _safetyBackupAvailable.value = backupManager.hasSafetyBackup()
        resumeEnrichmentAfter(result)
        result.messageRes(BackupOp.IMPORT)
    }

    private fun operation(block: suspend () -> Int) = guardedBusy {
        val message = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: AccessDenied) {
            R.string.backup_access_denied
        } catch (_: BackupConflict) {
            _history.value = null
            R.string.backup_conflict
        } catch (_: MissingBackup) {
            R.string.backup_none_remote
        } catch (_: EmptyCollection) {
            R.string.backup_empty_collection
        } catch (_: BackupArchive.TooLargeException) {
            R.string.backup_too_large
        } catch (_: Exception) {
            R.string.backup_operation_failed
        }
        channel.trySend(BackupEvent.Message(message))
    }

    private val channel = Channel<BackupEvent>(capacity = 4)
    val events: Flow<BackupEvent> = channel.receiveAsFlow()

    /** True while an export/import/share runs; the screen shows a blocking progress dialog (audit #5).
     *  These ops can take seconds with many photos, and import is a destructive replace-all. */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** True once a restore has left an auto safety-backup on hand; gates the "undo last restore" entry. */
    private val _safetyBackupAvailable = MutableStateFlow(false)
    val safetyBackupAvailable: StateFlow<Boolean> = _safetyBackupAvailable.asStateFlow()

    init {
        // A safety copy may survive a process restart, so reflect any existing one on open.
        viewModelScope.launch { _safetyBackupAvailable.value = backupManager.hasSafetyBackup() }
    }

    fun exportTo(uri: Uri) = guardedBusy {
        channel.trySend(BackupEvent.Message(backupManager.exportTo(uri).messageRes(BackupOp.EXPORT)))
    }

    fun importFrom(uri: Uri) = guardedBusy {
        val result = backupManager.importFrom(uri)
        channel.trySend(BackupEvent.Message(result.messageRes(BackupOp.IMPORT)))
        // A completed restore leaves a pre-import safety copy; surface the undo entry.
        _safetyBackupAvailable.value = backupManager.hasSafetyBackup()
        resumeEnrichmentAfter(result)
    }

    /** Undoes the last restore by reinstating the pre-import safety snapshot (auto safety-backup). */
    fun restoreSafetyBackup() = guardedBusy {
        val result = backupManager.restoreSafetyBackup()
        channel.trySend(BackupEvent.Message(result.messageRes(BackupOp.IMPORT)))
        // The snapshot is consumed by a successful undo; refresh so the entry hides and a
        // second tap can't re-restore a now-stale snapshot over newer data (finding #1).
        _safetyBackupAvailable.value = backupManager.hasSafetyBackup()
        resumeEnrichmentAfter(result)
    }

    /**
     * A restore swaps in an entirely different tea set (UX3-P2-17); its PENDING/QUEUED teas otherwise
     * wouldn't re-dispatch until the next board-open outlasts the resume cooldown. Kick them off now,
     * forcing past a cooldown a prior board-open may have primed. No-op on a failed/rejected import.
     */
    private fun resumeEnrichmentAfter(result: BackupResult) {
        if (result is BackupResult.Imported) enrichmentManager.resumePending(force = true)
    }

    fun share() = guardedBusy {
        val uri = backupManager.createShareUri()
        channel.trySend(
            if (uri != null) BackupEvent.Share(uri) else BackupEvent.Message(R.string.backup_share_failed),
        )
    }

    /**
     * Re-entrancy guard (UX2-P1-3, mirrors AddTeaViewModel's `_isSaving` pattern): every op here is
     * either destructive (import/restore replace the whole DB) or slow enough that a recomposition
     * race or fast double-tap could interleave two calls before the blocking dialog even renders.
     * Set synchronously (before the launch) so a second call on the same frame sees it.
     */
    private fun guardedBusy(block: suspend () -> Unit) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                block()
            } finally {
                _busy.value = false
            }
        }
    }

    /** Which user-initiated operation produced a [BackupResult], so a bare [BackupResult.Failed] can
     *  say WHAT failed (UX-P2-6) instead of one undifferentiated message for export/import/share. */
    private enum class BackupOp { EXPORT, IMPORT }

    @StringRes
    private fun BackupResult.messageRes(op: BackupOp): Int = when (this) {
        is BackupResult.Exported -> R.string.backup_export_done
        is BackupResult.Imported ->
            if (undoUnavailable) R.string.backup_import_done_no_undo else R.string.backup_import_done
        BackupResult.InvalidFile -> R.string.backup_invalid_file
        BackupResult.IncompatibleVersion -> R.string.backup_incompatible_version
        BackupResult.IncompleteArchive -> R.string.backup_incomplete_archive
        BackupResult.TooLarge -> R.string.backup_too_large
        BackupResult.Failed -> when (op) {
            BackupOp.EXPORT -> R.string.backup_export_failed
            BackupOp.IMPORT -> R.string.backup_import_failed
        }
    }
}
