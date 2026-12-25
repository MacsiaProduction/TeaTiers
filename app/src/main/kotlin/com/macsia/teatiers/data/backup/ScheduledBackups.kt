package com.macsia.teatiers.data.backup

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class BackupSettings(
    val connected: Boolean = false,
    val automatic: Boolean = false,
    val remoteTime: Long? = null,
    val remoteError: Boolean = false,
)

private val credential = stringPreferencesKey("backup_device")
private val auto = booleanPreferencesKey("backup_auto")
private val remoteAt = longPreferencesKey("backup_remote_at")
private val remoteFailed = booleanPreferencesKey("backup_remote_error")
private const val JOB_ID = 11403

@Singleton
class ScheduledBackups @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: DataStore<Preferences>,
    private val manager: BackupManager,
    private val keys: DeviceCredential,
    private val remote: BackupRemote,
) {
    private val mutex = Mutex()
    val settings = store.data.map { p ->
        BackupSettings(
            connected = p[credential] != null,
            automatic = p[auto] == true,
            remoteTime = p[remoteAt],
            remoteError = p[remoteFailed] == true,
        )
    }

    private suspend fun <T> exclusive(block: suspend () -> T) =
        withContext(Dispatchers.IO) { mutex.withLock { block() } }

    suspend fun activate(code: String) = exclusive {
        check(store.data.first()[credential] == null)
        val token = remote.activate(code)
        try {
            val value = keys.seal(token)
            store.edit { it[credential] = value }
        } catch (e: Exception) {
            runCatching { remote.revoke(token) }
            throw e
        }
    }

    suspend fun disconnect() = exclusive {
        val encrypted = store.data.first()[credential] ?: return@exclusive
        remote.revoke(keys.open(encrypted))
        store.edit {
            it.remove(credential)
            it.remove(remoteAt)
            it.remove(remoteFailed)
            it[auto] = false
        }
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
    }

    suspend fun setAutomatic(enabled: Boolean) = exclusive { schedule(enabled) }

    private suspend fun schedule(enabled: Boolean) {
        val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java))
        if (enabled) {
            val p = store.data.first()
            check(p[credential] != null)
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, BackupJobService::class.java))
                .setPeriodic(TimeUnit.HOURS.toMillis(6)).setPersisted(true)
                .setRequiresStorageNotLow(true).build()
            check(scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS)
        } else {
            scheduler.cancel(JOB_ID)
        }
        store.edit { it[auto] = enabled }
    }

    suspend fun save(background: Boolean): Boolean = exclusive {
        val prefs = store.data.first()
        if (background && prefs[auto] != true) return@exclusive true
        val device = checkNotNull(prefs[credential])
        try {
            manager.withSnapshot { file, count ->
                if (count == 0) throw EmptyCollection()
                remote.upload(keys.open(device), file, file.inputStream().use { it.sha256() })
                store.edit {
                    it[remoteAt] = System.currentTimeMillis()
                    it[remoteFailed] = false
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.edit { it[remoteFailed] = true }
            throw e
        }
    }

    suspend fun restore(): BackupResult = exclusive {
        val value = checkNotNull(store.data.first()[credential])
        val temp = File.createTempFile("download-", ".zip", context.cacheDir)
        try {
            remote.download(keys.open(value), temp)
            manager.importFrom(Uri.fromFile(temp))
        } finally {
            temp.delete()
        }
    }
}

internal class EmptyCollection : Exception()

@AndroidEntryPoint
class BackupJobService : JobService() {
    @Inject lateinit var backups: ScheduledBackups
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = scope.launch {
            val ok = try {
                backups.save(background = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: EmptyCollection) {
                true
            } catch (_: AccessDenied) {
                true
            } catch (_: Exception) {
                false
            }
            ensureActive()
            jobFinished(params, !ok)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
