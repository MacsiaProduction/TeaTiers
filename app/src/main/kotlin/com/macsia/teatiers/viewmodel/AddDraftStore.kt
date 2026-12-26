package com.macsia.teatiers.viewmodel

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal data class PendingTea(
    val form: AddTeaForm,
    val photos: List<DraftPhoto>,
    val batch: ScanBatch,
    val review: ScanUiState.Review?,
    val forceNew: Boolean,
) {
    val empty get() = form == AddTeaForm() && photos.isEmpty() && batch.photos.isEmpty() && review == null
}

@Serializable
private data class SavedTea(
    val form: AddTeaForm,
    val photos: List<String>,
    val scans: List<String>,
    val retry: Set<Int>,
    val forceNew: Boolean,
    val card: ScannedCard?,
    val transcript: String,
    val suggestions: List<String>,
    val cleared: Set<ScanField>,
    val firstPhoto: Int,
)

/** Temporary private files only. Neither Room exports nor Android backups include this directory. */
@Singleton
class AddDraftStore @Inject constructor(@ApplicationContext private val context: Context) {
    private val lock = Mutex()
    private val root get() = File(context.noBackupFilesDir, "tea-drafts")
    private fun directory(key: String) = File(root, UUID.nameUUIDFromBytes(key.toByteArray()).toString())

    internal suspend fun load(key: String): PendingTea? = withContext(Dispatchers.IO) {
        lock.withLock {
            val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
            root.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
            val dir = directory(key)
            val file = AtomicFile(File(dir, "draft.json"))
            if (!file.baseFile.exists() && !File(dir, "draft.json.bak").exists()) return@withLock null
            val data = Json.decodeFromString<SavedTea>(file.readFully().decodeToString())
            fun image(id: String): Uri {
                val path = File(dir, UUID.fromString(id).toString())
                require(path.isFile)
                return Uri.fromFile(path)
            }
            val photos = data.photos.map { DraftPhoto(it, image(it)) }
            val batch = ScanBatch(data.scans.map(::image), data.retry)
            val review = data.card?.let {
                ScanUiState.Review(data.transcript, data.suggestions, draft = it,
                    cleared = data.cleared, photo = data.firstPhoto, failed = data.retry.size,
                    count = data.scans.size - data.retry.size)
            }
            PendingTea(data.form, photos, batch, review, data.forceNew)
        }
    }

    internal suspend fun save(key: String, tea: PendingTea) = withContext(Dispatchers.IO) {
        lock.withLock {
            val dir = directory(key)
            if (tea.empty) {
                if (dir.exists()) check(dir.deleteRecursively())
                return@withLock
            }
            check(dir.mkdirs() || dir.isDirectory)
            fun image(uri: Uri): String {
                val local = uri.path?.let(::File)
                if (uri.scheme == "file" && local?.parentFile == dir && local.isFile) return local.name
                val id = UUID.nameUUIDFromBytes(uri.toString().toByteArray()).toString()
                val target = File(dir, id)
                if (!target.exists()) {
                    AtomicFile(target).writeSafely { output ->
                        checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var size = 0
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                size += n
                                require(size <= 25 * 1024 * 1024)
                                output.write(buffer, 0, n)
                            }
                            require(size > 0)
                        }
                    }
                }
                return id
            }
            val review = tea.review
            val data = SavedTea(tea.form, tea.photos.map { image(it.uri) }, tea.batch.photos.map(::image),
                tea.batch.failed, tea.forceNew, review?.card(tea.form), review?.text.orEmpty(),
                review?.suggestions.orEmpty(), review?.cleared.orEmpty(), review?.photo ?: 1)
            AtomicFile(File(dir, "draft.json")).writeSafely { it.write(Json.encodeToString(data).toByteArray()) }
            val used = (data.photos + data.scans + "draft.json").toSet()
            dir.listFiles()?.filter { it.name !in used }?.forEach { it.delete() }
            Unit
        }
    }

    private fun AtomicFile.writeSafely(write: (java.io.FileOutputStream) -> Unit) {
        val stream = startWrite()
        try {
            write(stream)
            finishWrite(stream)
        } catch (e: Exception) {
            failWrite(stream)
            throw e
        }
    }
}
