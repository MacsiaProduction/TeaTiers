package com.macsia.teatiers

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import com.macsia.teatiers.data.db.MIGRATION_6_7
import com.macsia.teatiers.data.db.MIGRATION_7_8
import com.macsia.teatiers.data.db.MIGRATION_8_9
import com.macsia.teatiers.data.db.MIGRATION_9_10
import com.macsia.teatiers.data.repository.CatalogDetailResult
import com.macsia.teatiers.data.repository.CatalogSearchResult
import com.macsia.teatiers.data.repository.DefaultCatalogRepository
import com.macsia.teatiers.data.repository.DetailCache
import com.macsia.teatiers.data.repository.OcrResult
import com.macsia.teatiers.di.NetworkModule
import java.io.ByteArrayOutputStream
import java.util.UUID
import org.json.JSONObject
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.macsia.teatiers.data.backup.BackupEntry
import com.macsia.teatiers.data.backup.BackupManager
import com.macsia.teatiers.data.backup.BackupResult
import com.macsia.teatiers.data.db.TastingEntity
import com.macsia.teatiers.data.db.toDomain
import com.macsia.teatiers.data.db.toEntities
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.data.db.TeaDatabase
import com.macsia.teatiers.data.photos.AndroidPhotoStore
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

class PrivateRestoreTest {
    private fun report(message: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("proof", message) })
    }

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
                val records = sample.copy(firstPackId = "first", receiptKey = "synthetic").toEntities().purchases
                dao.insertPurchases(records)
                dao.setReorder(sample.id, true)
                dao.deletePurchasesFor(sample.id)
                check(runCatching { dao.insertPurchases(records) }.isFailure)
                check(dao.updateStock(sample.id, "AVAILABLE", 150000, 50125, 100000) == 1)
                val entries = listOf(
                    TastingEntity("a", sample.id, 100, 4, "90 °C", "Мёд"),
                    TastingEntity("b", sample.id, 200, 5, "95 °C", "Фрукты"),
                )
                dao.insertTastings(entries)
                val manager = BackupManager(isolated, dao, AndroidPhotoStore(isolated))
                manager.withSnapshot { file, count ->
                    check(count == 1)
                    check(dao.removeTasting(sample.id, "a") == 1)
                    check(dao.removeTasting("another", "b") == 0)
                    check(manager.importFrom(android.net.Uri.fromFile(file)) is BackupResult.Imported)
                    val tea = checkNotNull(dao.loadTea(sample.id)).toDomain()
                    check(tea.buyAgain && tea.receiptKey == "synthetic" && tea.firstPackId == "first")
                    check(tea.purchaseLocations.isEmpty())
                    check(tea.tastings.map { it.note } == listOf("Фрукты", "Мёд"))
                    check(tea.notes == sample.notes && tea.inventory.per100g == 66667L && tea.inventory.remainingMg == 50125L)
                    check(manager.restoreSafetyBackup() is BackupResult.Imported)
                    check(dao.allTastings() == listOf(entries.last()))
                    val original = checkNotNull(dao.loadTeaRow(sample.id))
                    check(original.remainingMg == 50125L)
                    check(runCatching { dao.insertTastings(listOf(entries.last())) }.isFailure)
                    dao.insertTastings(listOf(entries.first()))
                    check(dao.editTasting(sample.id, "a", 300L, 5, "95 °C", "茶") == 1)
                    check(dao.allTastings().first().tastedAt == 300L)
                    check(dao.removeTasting(sample.id, "a") == 1)
                    check(dao.loadTeaRow(sample.id) == original)
                }
            }
        } finally {
            scratch.close()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun upgradeFromReleasedSchema() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val path = "migration-drill-${UUID.randomUUID()}.db"
        val schema = ctx.assets.open("com.macsia.teatiers.data.db.TeaDatabase/6.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        try {
            ctx.openOrCreateDatabase(path, 0, null).use { db ->
                val tables = schema.getJSONArray("entities")
                for (i in 0 until tables.length()) {
                    val table = tables.getJSONObject(i)
                    fun applySql(row: JSONObject) {
                        db.execSQL(row.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
                    }
                    applySql(table)
                    table.optJSONArray("indices")?.let { indices ->
                        for (j in 0 until indices.length()) applySql(indices.getJSONObject(j))
                    }
                }
                db.execSQL("INSERT INTO teas (id,nameRu,type,notes,catalogTeaId,enrichmentState) " +
                    "VALUES('demo','Чай','RED','茶',1,'DONE')")
                db.version = 6
            }
            val migrated = Room.databaseBuilder(ctx, TeaDatabase::class.java, path)
                .addMigrations(MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).build()
            try {
                val rows = runBlocking { migrated.teaDao().exportSnapshot() }
                check(rows.teas.single().notes == "茶" && rows.catalogRefs.single().id == 1L)
                report("room_6_10=ok")
            } finally { migrated.close() }
        } finally { ctx.deleteDatabase(path) }
    }

    @Test
    fun catalogScanAndOfflineDetail() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val scratch = Room.inMemoryDatabaseBuilder(ctx, TeaDatabase::class.java).build()
        val tmp = Files.createTempDirectory(ctx.cacheDir.toPath(), "catalog-drill").toFile()
        try {
            val json = NetworkModule.provideJson()
            val cache = DetailCache(tmp, json)
            val client = NetworkModule.provideOkHttpClient()
            fun catalog(http: okhttp3.OkHttpClient) = DefaultCatalogRepository(
                NetworkModule.provideCatalogApi(NetworkModule.provideRetrofit(http, json)),
                scratch.catalogDao(), json, cache,
            )
            runBlocking {
                val live = catalog(client)
                val label = "Лунцзин"
                val result = live.search(label) as CatalogSearchResult.Loaded
                check(!result.fromCache)
                val tea = result.teas.first { it.nameRu == label }
                check(!(live.detail(tea.id) as CatalogDetailResult.Loaded).fromCache)
                val offline = catalog(client.newBuilder().addInterceptor { throw java.io.IOException() }.build())
                check((offline.detail(tea.id) as CatalogDetailResult.Loaded).fromCache)
                check((offline.search(label) as CatalogSearchResult.Loaded).fromCache)
                report("catalog=ok offline_search=ok offline_detail=ok")
                val image = Bitmap.createBitmap(840, 220, Bitmap.Config.ARGB_8888)
                Canvas(image).apply {
                    drawColor(Color.WHITE)
                    drawText(label, 45f, 145f, Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 116f; color = Color.BLACK })
                }
                val bytes = ByteArrayOutputStream().use {
                    image.compress(Bitmap.CompressFormat.JPEG, 95, it)
                    it.toByteArray()
                }
                val recognized = live.ocr(bytes)
                check(recognized is OcrResult.Recognized) { recognized.javaClass.simpleName }
                val names = offline.suggestNames(recognized.text, recognized.corrected)
                check(label in names) { "Synthetic label did not match: ${recognized.corrected.take(35)}" }
                report("label=ok candidates=${names.size}")
            }
        } finally {
            scratch.close()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun readOnlyRestoreDrill() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val entry = EntryPointAccessors.fromApplication(context, BackupEntry::class.java)
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "restore-drill").toFile()
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir(): File = temp.resolve("files").apply { mkdirs() }
            override fun getCacheDir(): File = temp.resolve("cache").apply { mkdirs() }
        }
        val scratch = Room.inMemoryDatabaseBuilder(context, TeaDatabase::class.java).build()
        try {
            runBlocking {
                val backups = entry.backups()
                val status = backups.settings.first()
                check(status.connected)
                val purchases = backups.purchases()
                check(purchases.all { it.title.isNotBlank() })
                report("private_inbox=ok rows=" + purchases.size)
                val versions = backups.history()
                check(versions.isNotEmpty())
                val manager = BackupManager(isolated, scratch.teaDao(), AndroidPhotoStore(isolated))
                val before = entry.database().teaDao().exportSnapshot()
                for (version in listOf(versions.first(), versions.last()).distinct()) {
                    val result = backups.readArchive(version) { manager.importFrom(it) }
                    check(result is BackupResult.Imported && result.teaCount == version.teas)
                    val rows = scratch.teaDao().exportSnapshot()
                    check(rows.boards.size == version.boards && rows.photos.size == version.photos)
                    check(rows.teas.count { !it.notes.isNullOrEmpty() } == version.notes)
                    check(rows.photos.filter { it.uri.startsWith("/") }.all { File(it.uri).canonicalFile.startsWith(temp.canonicalFile) })
                }
                if (versions.size > 1) check(manager.restoreSafetyBackup() is BackupResult.Imported)
                check(before == entry.database().teaDao().exportSnapshot())
                report("versions=${versions.size} restore_undo=ok automatic=${status.automatic}")
                if (status.automatic) {
                    val jobs = WorkManager.getInstance(context).getWorkInfosForUniqueWork("collection-periodic").get()
                    check(jobs.count { !it.state.isFinished } == 1)
                    report("unique_periodic=ok")
                }
            }
        } finally {
            scratch.close()
            temp.deleteRecursively()
        }
    }
}
