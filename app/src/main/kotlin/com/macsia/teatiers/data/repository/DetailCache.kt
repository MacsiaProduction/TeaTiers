package com.macsia.teatiers.data.repository

import android.content.Context
import com.macsia.teatiers.BuildConfig
import com.macsia.teatiers.data.remote.dto.TeaDetailDto
import com.macsia.teatiers.data.update.Sha256
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.serialization.json.Json

/** Small, disposable, endpoint-scoped cache. Never used after an HTTP error or a withdrawal. */
class DetailCache internal constructor(private val dir: File, private val json: Json) {
    @Inject constructor(@ApplicationContext context: Context, json: Json) :
        this(File(context.cacheDir, "details-" + Sha256.ofBytes(BuildConfig.CATALOG_BASE_URL.toByteArray())), json)

    @Synchronized
    fun remember(id: Long, dto: TeaDetailDto) {
        runCatching {
            val file = File(dir, "$id.json")
            file.delete()
            if (dto.id != id || dto.status != "active") return
            val bytes = json.encodeToString(dto).toByteArray()
            if (bytes.size > 256 * 1024) return
            dir.mkdirs()
            file.writeBytes(bytes)
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(100)?.forEach { it.delete() }
        }
    }

    @Synchronized
    fun read(id: Long): TeaDetailDto? = runCatching {
        val file = File(dir, "$id.json")
        if (System.currentTimeMillis() - file.lastModified() !in 0..TimeUnit.DAYS.toMillis(7)) return null
        json.decodeFromString<TeaDetailDto>(file.readText()).takeIf { it.id == id && it.status == "active" }
    }.getOrNull()

    @Synchronized
    fun forget(id: Long) {
        File(dir, "$id.json").delete()
    }
}
