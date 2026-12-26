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
import com.macsia.teatiers.viewmodel.ScanUiState
import com.macsia.teatiers.viewmodel.append
import com.macsia.teatiers.viewmodel.card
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
                val tea = preview.copy(nameRu = "Мой Дянь Хун").applyTo(form).toTea()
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
                    check(edit.origin == "Юньнань · 雲南省" && edit.notes == "150克")
                    check(edit.nameZh in saved.secondaryName && edit.pinyin in saved.secondaryName)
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
