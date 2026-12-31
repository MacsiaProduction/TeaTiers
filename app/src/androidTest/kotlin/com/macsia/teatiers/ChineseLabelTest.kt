package com.macsia.teatiers

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.macsia.teatiers.data.db.TeaDatabase
import com.macsia.teatiers.data.db.toDomain
import com.macsia.teatiers.data.db.toEntities
import com.macsia.teatiers.data.photos.AndroidImageReader
import com.macsia.teatiers.data.repository.DefaultCatalogRepository
import com.macsia.teatiers.data.repository.OcrResult
import com.macsia.teatiers.di.NetworkModule
import com.macsia.teatiers.ui.board.ScannedCardDialog
import com.macsia.teatiers.ui.theme.TeaTiersTheme
import com.macsia.teatiers.viewmodel.AddTeaForm
import com.macsia.teatiers.viewmodel.AddDraftStore
import com.macsia.teatiers.viewmodel.PendingTea
import com.macsia.teatiers.viewmodel.ScanBatch
import com.macsia.teatiers.viewmodel.ScanField
import com.macsia.teatiers.viewmodel.filterMyTeas
import com.macsia.teatiers.viewmodel.ScanUiState
import com.macsia.teatiers.viewmodel.append
import com.macsia.teatiers.viewmodel.card
import com.macsia.teatiers.viewmodel.refined
import com.macsia.teatiers.viewmodel.toForm
import com.macsia.teatiers.viewmodel.toTea
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

class ChineseLabelTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun report(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("proof", message) })
    }

    @Test
    fun reopenAfterSaving() {
        val path = "label-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, TeaDatabase::class.java, path).build()
        try {
            runBlocking {
                val form = AddTeaForm()
                val preview = ScanUiState.Review("滇紅茶")
                    .append(ScanUiState.Review("滇红茶\n150克\n產地：雲南省"), form).card(form)
                check(preview.nameRu == "Дянь Хун" && preview.pinyin == "diān hóng chá")
                val tea = preview.copy(nameRu = "Мой Дянь Хун", variety = "工夫红茶").applyTo(form).toTea()
                val writer = open()
                try {
                    writer.teaDao().insertTeas(listOf(tea.toEntities().tea))
                } finally { writer.close() }
                val reader = open()
                try {
                    val saved = checkNotNull(reader.teaDao().loadTea(tea.id)).toDomain()
                    val edit = saved.toForm()
                    check(saved.displayName == "Мой Дянь Хун")
                    check(edit.nameZh == "滇紅茶" && edit.pinyin == "diān hóng chá")
                    check(edit.product == "工夫红茶")
                    check(edit.origin == "Юньнань · 雲南省" && edit.notes == "150克")
                    check(edit.nameZh in saved.secondaryName && edit.pinyin in saved.secondaryName)
                    for (q in listOf("滇红", "滇紅", "dianhong", "diān hóng", "Юньнань красный")) {
                        check(filterMyTeas(listOf(saved), q, null).single().id == saved.id)
                    }
                    report("saved_reopened=ok manual=ok traditional=ok")
                } finally { reader.close() }
            }
        } finally { context.deleteDatabase(path) }
    }

    @Test
    fun reviewShowsBothScriptsAndConfirmsWithoutWritingToTheLiveCollection() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val confirmed = CountDownLatch(1)
        val current = mutableStateOf(ScanUiState.Review("滇紅茶"))
        val form = AddTeaForm()
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    TeaTiersTheme {
                        ScannedCardDialog(
                            review = current.value,
                            batch = ScanBatch(),
                            onRetry = {},
                            onEdit = { card, text -> current.value = current.value.copy(draft = card, text = text) },
                            onAddPhoto = { card, text ->
                                current.value = current.value.copy(draft = card, text = text)
                                    .append(ScanUiState.Review("滇红茶\n150克\n產地：雲南省"), form)
                            },
                            form = form, onCancel = {}, onSearch = {}, onUseText = {},
                            onConfirm = { card, save ->
                                val sample = card.applyTo(form)
                                if (save && card.weight == "150克" && sample.nameZh == "滇紅茶" && sample.nameRu == "Дянь Хун" &&
                                    sample.pinyin == "diān hóng chá" && sample.origin == "Юньнань · 雲南省"
                                ) confirmed.countDown()
                            },
                        )
                    }
                }
            }
            val automation = instrumentation.uiAutomation
            val deadline = SystemClock.elapsedRealtime() + 8000
            val add = activity.getString(R.string.scan_add_photo, 1, 4)
            val save = activity.getString(R.string.scan_save)
            val labels = listOf("滇紅茶", "Дянь Хун", "diān hóng chá", "雲南省")
            var seen = emptyList<Boolean>()
            var clicked = false
            // Android 9 can return no text-query hits for Compose virtual children.
            fun nodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList {
                add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let { addAll(nodes(it)) }
            }
            while (SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(250)
                val root = automation.rootInActiveWindow ?: continue
                if (root.packageName?.toString() != context.packageName) continue
                val tree = nodes(root)
                seen = labels.map { value -> tree.any { it.text?.contains(value) == true } }
                val target = if (current.value.count == 1) add else save
                if (target == save && !seen.all { it }) continue
                var button = tree.firstOrNull { it.text?.toString() == target }
                while (button != null && !button.isClickable) button = button.parent
                clicked = button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                if (clicked && target == save) break
            }
            check(confirmed.await(2, TimeUnit.SECONDS)) { "Review fields=$seen clicked=$clicked" }
            report("review_ui=ok confirm=ok")
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    @Test
    fun recoverUnfinishedReview() {
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "draft-test").toFile()
        val local = object : android.content.ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = root
        }
        try {
            runBlocking {
                val form = AddTeaForm(notes = "Заметка", batch = "B-47")
                val first = ScanUiState.Review("滇紅茶\n100克\n茶")
                val merged = first.append(ScanUiState.Review("滇红茶\n150克\n茶"), form)
                val review = merged.copy(draft = merged.card(form).copy(nameRu = "Моё название"))
                val sources = List(3) { File(root, "image$it").apply { writeText("bytes$it") } }
                val batch = ScanBatch(sources.map(Uri::fromFile), setOf(2))
                AddDraftStore(local).save("a", PendingTea(form, emptyList(), batch, review, true))
                sources.forEach { it.delete() }
                val restarted = AddDraftStore(local)
                check(restarted.load("b") == null)
                val draft = checkNotNull(restarted.load("a"))
                val card = checkNotNull(draft.review?.draft)
                check(card.nameRu == "Моё название" && draft.form == form && draft.forceNew)
                check(draft.batch.failed == setOf(2))
                check(File(checkNotNull(draft.batch.photos.last().path)).readText() == "bytes2")
                val selected = card.choose(ScanField.WEIGHT, card.conflicts.getValue(ScanField.WEIGHT).last())
                check(selected.ready && selected.weight == "150克")
                val blank = PendingTea(AddTeaForm(), emptyList(), ScanBatch(), null, false)
                restarted.save("a", blank)
                check(restarted.load("a") == null)
                restarted.save("a", blank.copy(form = form))
                val dir = root.resolve("tea-drafts").listFiles().orEmpty().single()
                check(dir.setLastModified(1) && restarted.load("a") == null && !dir.exists())
                report("draft_reopen=ok retry=ok cleanup=ok")
            }
        } finally { root.deleteRecursively() }
    }

    @Test
    fun privatePackagingPhotos() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("packagingDrill") == "true")
        val scratch = Room.inMemoryDatabaseBuilder(context, TeaDatabase::class.java).build()
        try {
            val json = NetworkModule.provideJson()
            val api = NetworkModule.provideCatalogApi(NetworkModule.provideRetrofit(NetworkModule.provideOkHttpClient(), json))
            val repo = DefaultCatalogRepository(api, scratch.catalogDao(), json)
            val reader = AndroidImageReader(context)
            val dir = File(context.cacheDir, "tea-label-test")
            val files = dir.listFiles().orEmpty().filter { it.extension in setOf("jpg", "webp") }.sorted()
            check(files.isNotEmpty())
            runBlocking {
                val fullDrill = InstrumentationRegistry.getArguments().getString("privateDrill") == "true"
                val pages = files.mapIndexed { i, file ->
                    // The full drill also sends synthetic labels and a catalog photo. Pace
                    // pairs within the normal ten-request/minute budget, outside the timings.
                    if (fullDrill && i > 0) kotlinx.coroutines.delay(12_000)
                    val bytes = checkNotNull(reader.read(Uri.fromFile(file)))
                    val start = SystemClock.elapsedRealtime()
                    val preview = repo.ocr(bytes, preview = true)
                    check(preview is OcrResult.Recognized && preview.preview) { preview.javaClass.simpleName }
                    val first = ScanUiState.Review(preview.corrected, raw = preview.text)
                    val initial = first.card(AddTeaForm())
                    val previewMs = SystemClock.elapsedRealtime() - start
                    report("preview=$i ms=$previewMs title=${initial.name.take(36)} weight=${initial.weight} " +
                        "check=${initial.checkWeight} brand=${initial.vendor.take(18)} variety=${initial.variety.take(30)} " +
                        "origin=${initial.origin.take(35)} type=${initial.type}")
                    val result = repo.ocr(bytes)
                    check(result is OcrResult.Recognized) { result.javaClass.simpleName }
                    val page = first.refined(first, ScanUiState.Review(result.corrected, raw = result.text), AddTeaForm())
                    val card = page.card(AddTeaForm())
                    val totalMs = SystemClock.elapsedRealtime() - start
                    report("variety=$i value=${card.variety} hint=${card.suggestedOrigin} recipe=${card.temperature} ${card.time}")
                    report("photo=$i ms=$totalMs title=${card.name.take(36)} " +
                        "weight=${card.weight} uncertain=${card.checkWeight} brand=${card.vendor.take(18)} " +
                        "origin=${card.origin.take(35)} type=${card.type} pinyin=${card.pinyin.take(38)}")
                    page
                }
                if (pages.size > 1) {
                    val pair = pages.first().append(pages[1], AddTeaForm()).card(AddTeaForm())
                    check(pair.conflicts.isEmpty() || !pair.ready)
                    report("pair_conflicts=${pair.conflicts.keys}")
                }
            }
        } finally { scratch.close() }
    }

    @Test
    fun syntheticLabels() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val scratch = Room.inMemoryDatabaseBuilder(context, TeaDatabase::class.java).build()
        try {
            val json = NetworkModule.provideJson()
            val api = NetworkModule.provideCatalogApi(NetworkModule.provideRetrofit(NetworkModule.provideOkHttpClient(), json))
            val repo = DefaultCatalogRepository(api, scratch.catalogDao(), json)
            val samples = listOf(
                listOf("金芽工夫红茶", "产地：云南省凤庆县", "净含量：100克"),
                listOf("滇紅茶", "產地：雲南省", "淨含量：150克"),
                listOf("凤庆红茶", "净含量：60克"),
            )
            val origins = listOf("Юньнань, Фэнцин · 云南省凤庆县", "Юньнань · 雲南省", "")
            val failed = mutableListOf<Int>()
            runBlocking {
                samples.forEachIndexed { index, lines ->
                    val image = Bitmap.createBitmap(1000, 400, Bitmap.Config.ARGB_8888)
                    Canvas(image).apply {
                        drawColor(Color.WHITE)
                        lines.forEachIndexed { row, value ->
                            drawText(value, 58f, 108f + 112f * row, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                textSize = if (row == 0) 83f else 55f
                                color = Color.BLACK
                            })
                        }
                    }
                    val input = File.createTempFile("label", ".png", context.cacheDir)
                    val bytes = try {
                        input.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        checkNotNull(AndroidImageReader(context).read(Uri.fromFile(input)))
                    } finally {
                        image.recycle()
                        input.delete()
                    }
                    val start = SystemClock.elapsedRealtime()
                    val result = repo.ocr(bytes)
                    val elapsed = SystemClock.elapsedRealtime() - start
                    check(result is OcrResult.Recognized) { result.javaClass.simpleName }
                    val card = ScanUiState.Review(result.corrected, raw = result.text).card(AddTeaForm())
                    val name = card.name == lines.first()
                    val region = card.origin == origins[index]
                    val weight = card.weight.filter(Char::isDigit) == lines.last().filter(Char::isDigit)
                    report("sample=$index ms=$elapsed zh=$name region=$region weight=$weight ru=${card.nameRu} py=${card.pinyin}")
                    if (!name || !region || !weight || card.nameRu.isBlank() || card.pinyin.isBlank()) {
                        failed += index
                        report("synthetic=${result.corrected.replace('\n', '|').take(118)}")
                        report("raw=${result.text.replace('\n', '|').take(118)}")
                    }
                }
            }
            check(failed.isEmpty()) { "Label mismatches: $failed" }
        } finally { scratch.close() }
    }
}
