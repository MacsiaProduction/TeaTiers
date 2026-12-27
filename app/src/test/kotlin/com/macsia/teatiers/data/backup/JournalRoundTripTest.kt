package com.macsia.teatiers.data.backup

import android.app.Application
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.macsia.teatiers.data.db.TastingEntity
import com.macsia.teatiers.data.db.toDomain
import com.macsia.teatiers.data.db.toEntities
import com.macsia.teatiers.domain.model.StockUse
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.data.db.TeaDatabase
import com.macsia.teatiers.data.photos.AndroidPhotoStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class JournalRoundTripTest {
    @Test
    fun journalArchiveAndUndo() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val tmp = Files.createTempDirectory(ctx.cacheDir.toPath(), "journal-test").toFile()
        val isolated = object : ContextWrapper(ctx) {
            override fun getFilesDir(): File = tmp.resolve("files").apply { mkdirs() }
            override fun getCacheDir(): File = tmp.resolve("cache").apply { mkdirs() }
        }
        val scratch = Room.inMemoryDatabaseBuilder(ctx, TeaDatabase::class.java).build()
        try {
            runBlocking {
                val dao = scratch.teaDao()
                val sample = Tea(id = "sample", nameZh = "滇紅茶", type = TeaType.BLACK, notes = "Общая заметка")
                dao.insertTeas(listOf(sample.toEntities().tea))
                check(dao.updateStock(sample.id, "AVAILABLE", 150000, 50125, 100000) == 1)
                val entries = listOf(
                    TastingEntity("a", sample.id, 100, 4, "90 °C", "Мёд"),
                    TastingEntity("b", sample.id, 200, 5, "95 °C", "Фрукты"),
                )
                dao.insertTastings(entries)
                dao.updateTeaFields(sample.id, "Дянь Хун", sample.nameZh, null, null, "BLACK", null,
                    sample.notes, null, null, null, null, null)
                check(dao.loadTeaRow(sample.id)?.remainingMg == 50125L)
                val manager = BackupManager(isolated, dao, AndroidPhotoStore(isolated))
                manager.withSnapshot { file, count ->
                    check(count == 1)
                    check(dao.removeTasting(sample.id, "a") == 1)
                    check(dao.removeTasting("another", "b") == 0)
                    check(manager.importFrom(android.net.Uri.fromFile(file)) is BackupResult.Imported)
                    val tea = checkNotNull(dao.loadTea(sample.id)).toDomain()
                    check(tea.tastings.map { it.note } == listOf("Фрукты", "Мёд"))
                    check(tea.notes == sample.notes && tea.inventory.per100g == 66667L && tea.inventory.remainingMg == 50125L)
                    check(manager.restoreSafetyBackup() is BackupResult.Imported)
                    check(dao.allTastings() == listOf(entries.last()))
                    val portion = StockUse(50125, 5125)
                    // Duplicate ID after the stock write must roll back both operations.
                    check(runCatching { dao.recordWithStock(entries.last(), portion) }.isFailure)
                    check(dao.loadTeaRow(sample.id)?.remainingMg == 50125L)
                    dao.recordWithStock(entries.first(), portion)
                    check(dao.loadTeaRow(sample.id)?.remainingMg == 45000L)
                    val third = entries.last().copy(id = "c")
                    check(runCatching { dao.recordWithStock(third, portion) }.isFailure)
                    check(dao.allTastings().size == 2)
                    dao.recordWithStock(third, StockUse(45000, 45000))
                    check(dao.loadTeaRow(sample.id)?.status == "FINISHED")
                    check(dao.removeTasting(sample.id, third.id) == 1)
                    check(dao.loadTeaRow(sample.id)?.remainingMg == 0L)
                }
            }
        } finally {
            scratch.close()
            tmp.deleteRecursively()
        }
    }
}
