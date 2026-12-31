package com.macsia.teatiers.data.backup

import android.content.Context
import android.net.Uri
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class BackupSettings(
    val connected: Boolean = false,
    val automatic: Boolean = false,
    val remoteTime: Long? = null,
    val remoteError: Boolean = false,
    val conflict: Boolean = false,
    val denied: Boolean = false,
    val checkedAt: Long? = null,
    val restored: Boolean = false,
)

private val handledProducts = stringSetPreferencesKey("handled_products")
private val credential = stringPreferencesKey("backup_device")
private val auto = booleanPreferencesKey("backup_auto")
private val remoteAt = longPreferencesKey("backup_remote_at")
private val remoteFailed = booleanPreferencesKey("backup_remote_error")
private val revision = stringPreferencesKey("backup_revision")
private val localContent = stringPreferencesKey("backup_content")
private val conflict = booleanPreferencesKey("backup_conflict")
private val denied = booleanPreferencesKey("backup_denied")
private val restored = booleanPreferencesKey("backup_restored")
private val checkedAt = longPreferencesKey("backup_server_checked")

// Ignore ZIP timestamps and the volatile export time. Hash the bytes of each photograph, too.
internal fun File.collectionFingerprint(): String = ZipFile(this).use { zip ->
    val data = zip.getInputStream(zip.getEntry(BACKUP_JSON_ENTRY)).bufferedReader().use { it.readText() }
    val fields = Json.parseToJsonElement(data).jsonObject - "exportedAtEpochMs" - "appVersion"
    buildString {
        append(fields.toSortedMap())
        zip.entries().asSequence().filter { it.name != BACKUP_JSON_ENTRY }.sortedBy { it.name }.forEach { entry ->
            append(zip.getInputStream(entry).use { it.sha256() })
        }
    }.byteInputStream().use { it.sha256() }
}

@Singleton
class ScheduledBackups @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: DataStore<Preferences>,
    private val manager: BackupManager,
    private val keys: DeviceCredential,
    private val remote: BackupRemote,
    private val jobs: BackupJobs,
) {
    private val mutex = Mutex()
    val settings = store.data.map { p ->
        BackupSettings(
            connected = p[credential] != null,
            automatic = p[auto] == true,
            remoteTime = p[remoteAt],
            remoteError = p[remoteFailed] == true,
            conflict = p[conflict] == true,
            denied = p[denied] == true,
            checkedAt = p[checkedAt],
            restored = p[restored] == true,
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
            it.remove(restored)
            it.remove(remoteAt)
            it.remove(remoteFailed)
            it.remove(localContent)
            it.remove(checkedAt)
            it.remove(revision)
            it.remove(conflict)
            it.remove(denied)
            it[auto] = false
        }
        jobs.cancel()
    }

    suspend fun setAutomatic(enabled: Boolean) = exclusive {
        store.edit {
            check(!enabled || it[credential] != null)
            if (enabled) it.remove(restored)
            it[auto] = enabled
        }
        if (enabled) jobs.schedule() else jobs.cancel()
    }

    suspend fun purchases() = withContext(Dispatchers.IO) {
        val prefs = store.data.first()
        val device = prefs[credential] ?: return@withContext emptyList()
        val handled = prefs[handledProducts].orEmpty()
        remote.purchases(keys.open(device)).distinctBy { it.key }.filterNot { it.key in handled }
            .takeIf { store.data.first()[credential] == device }.orEmpty()
    }

    suspend fun dismissProduct(key: String) {
        store.edit { it[handledProducts] = it[handledProducts].orEmpty() + key }
    }

    suspend fun history(): List<SnapshotInfo> = exclusive {
        val token = keys.open(checkNotNull(store.data.first()[credential]))
        remote.history(token)
    }

    suspend fun save(background: Boolean, confirmedHead: String? = null): Boolean = exclusive {
        val prefs = store.data.first()
        if (background && prefs[auto] != true) return@exclusive true
        if (background && (prefs[conflict] == true || prefs[denied] == true)) return@exclusive true
        val device = checkNotNull(prefs[credential])
        try {
            manager.withSnapshot { file, count ->
                if (count == 0) throw EmptyCollection()
                val token = keys.open(device)
                val fingerprint = file.collectionFingerprint()
                val expected = confirmedHead ?: prefs[revision]
                if (confirmedHead == null && fingerprint == prefs[localContent]) {
                    val head = remote.history(token).firstOrNull()
                    if (head == null || head.id != expected) throw BackupConflict()
                    store.edit {
                        it[checkedAt] = head.checkedAt ?: head.savedAt
                        it[remoteFailed] = false
                    }
                    return@withSnapshot
                }
                val saved = remote.upload(token, file, file.inputStream().use { it.sha256() }, expected)
                store.edit {
                    it[revision] = saved.id
                    it[localContent] = fingerprint
                    it[remoteAt] = saved.savedAt
                    it[checkedAt] = saved.checkedAt ?: saved.savedAt
                    it[conflict] = false
                    it[denied] = false
                    it[remoteFailed] = false
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.edit {
                it[remoteFailed] = e !is EmptyCollection
                if (e is BackupConflict) it[conflict] = true
                if (e is AccessDenied) it[denied] = true
            }
            throw e
        }
    }

    internal suspend fun <T> readArchive(version: SnapshotInfo, consume: suspend (Uri) -> T): T = exclusive {
        val value = checkNotNull(store.data.first()[credential])
        val temp = File.createTempFile("download-", ".zip", context.cacheDir)
        try {
            remote.download(keys.open(value), temp, version.id)
            consume(Uri.fromFile(temp))
        } finally {
            temp.delete()
        }
    }

    suspend fun restore(version: SnapshotInfo): BackupResult = readArchive(version) { uri ->
        val result = manager.importFrom(uri)
        if (result is BackupResult.Imported) {
            store.edit {
                it[revision] = version.id
                it[remoteAt] = version.savedAt
                it[restored] = true
                it.remove(localContent)
                it.remove(checkedAt)
                it[conflict] = false
                it[remoteFailed] = false
                it[auto] = false
            }
        }
        result
    }
}

internal class EmptyCollection : Exception()
