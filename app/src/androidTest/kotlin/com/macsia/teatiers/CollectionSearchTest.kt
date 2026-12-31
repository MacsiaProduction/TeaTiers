package com.macsia.teatiers

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.test.platform.app.InstrumentationRegistry
import com.macsia.teatiers.domain.model.Inventory
import com.macsia.teatiers.domain.model.TeaStatus
import com.macsia.teatiers.domain.model.FlavorDimension
import com.macsia.teatiers.ui.board.StockEditor
import com.macsia.teatiers.ui.board.TastingEditor
import com.macsia.teatiers.ui.board.CollectionFilters
import com.macsia.teatiers.viewmodel.TeaFilters
import com.macsia.teatiers.domain.model.Placement
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.domain.model.Tier
import com.macsia.teatiers.ui.board.BoardSearchDialog
import com.macsia.teatiers.ui.board.CollectionList
import com.macsia.teatiers.ui.theme.TeaTiersTheme
import com.macsia.teatiers.viewmodel.BoardUiState
import com.macsia.teatiers.viewmodel.MyTeaItem
import com.macsia.teatiers.viewmodel.MyTeasUiState
import com.macsia.teatiers.viewmodel.TierWithPlacements
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import org.junit.Test

class CollectionSearchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun nodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList {
        add(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { addAll(nodes(it)) }
    }

    private fun awaitNode(description: String, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + 7000
        while (SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(150)
            // Android 9 can lose the active accessibility root when a Compose dialog closes
            // even though the same activity is still focused. Resolve that window explicitly.
            val automation = instrumentation.uiAutomation
            val root = automation.rootInActiveWindow ?: run {
                val info = automation.serviceInfo
                val flag = android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                if (info.flags and flag == 0) {
                    info.flags = info.flags or flag
                    automation.serviceInfo = info
                }
                automation.windows.firstOrNull { it.isFocused }?.root
            } ?: continue
            if (root.packageName?.toString() == context.packageName) nodes(root).firstOrNull(test)?.let { return it }
        }
        error("Missing $description")
    }

    private fun click(label: String) {
        var node = awaitNode(label) { it.text?.contains(label) == true }
        while (!node.isClickable) node = checkNotNull(node.parent)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun enter(value: String) {
        val field = awaitNode("search") { it.isEditable }
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }))
    }

    @Test
    fun shareAcceptsOnlyAnOzonProductAndDropsTracking() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val intent = Intent(Intent.ACTION_SEND).setPackage(context.packageName).setType("text/plain")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_TEXT, "Улун https://www.ozon.ru/product/123/?tracking=test")
        check(intent.resolveActivity(context.packageManager)?.className == MainActivity::class.java.name)
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        try {
            awaitNode("canonical product") { it.text?.toString() == "https://www.ozon.ru/product/123/" }
            click(context.getString(R.string.action_cancel))
            instrumentation.runOnMainSync {
                activity.startActivity(Intent(intent).putExtra(Intent.EXTRA_TEXT, "https://www.ozon.ru/my/orderlist"))
            }
            awaitNode("invalid link warning") { it.text?.toString() == context.getString(R.string.ozon_invalid) }
            click(context.getString(android.R.string.ok))
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun reviewPurchaseWithoutChangingLiveCollection() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val saved = CountDownLatch(1)
        val product = com.macsia.teatiers.domain.model.OzonProduct("Улун", "123")
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    TeaTiersTheme {
                        com.macsia.teatiers.ui.board.PurchaseDialog(
                            product, false, listOf(com.macsia.teatiers.domain.model.Board(
                                "b", "Чай", emptyList(), emptyMap(), emptyList(),
                            )), emptyList(), false, false, {},
                        ) { board, tea ->
                            if (board == "b" && tea?.displayName == "Улун" && tea.receiptKey == product.key &&
                                tea.inventory.status == null) saved.countDown()
                        }
                    }
                }
            }
            click(context.getString(R.string.ozon_add))
            check(saved.await(5, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun journalAndStockDialogs() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val step = mutableStateOf(0)
        val saved = CountDownLatch(3)
        val stock = Inventory(TeaStatus.AVAILABLE, 150000, 50125, 100000)
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    TeaTiersTheme {
                        when (step.value) {
                            0 -> StockEditor(stock, { step.value = 1 }) {
                                if (it.status == TeaStatus.FINISHED && it.remainingMg == 0L && it.per100g == 66667L) saved.countDown()
                            }
                            1 -> TastingEditor(null, { step.value = 2 }, {}, "90 °C") { entry ->
                                if (entry.rating == 4 && entry.tastedAt > 0 && entry.brewing == "90 °C") saved.countDown()
                            }
                            2 -> CollectionFilters(TeaFilters(), { step.value = 3 }) {
                                if (it.ranges[FlavorDimension.SWEETNESS] == 3..5) saved.countDown()
                            }
                        }
                    }
                }
            }
            awaitNode("purchase form") { it.text?.contains(context.getString(R.string.stock_initial)) == true }
            val purchase = nodes(checkNotNull(instrumentation.uiAutomation.rootInActiveWindow))
            check(purchase.count { it.isEditable } == 2) // pack size and price only
            click(context.getString(R.string.stock_finished))
            click(context.getString(R.string.action_save))
            awaitNode("rating") { it.text?.contains(context.getString(R.string.journal_rating)) == true }
            click("4")
            click(context.getString(R.string.action_cancel))
            click(context.getString(R.string.discard_changes_keep))
            click(context.getString(R.string.journal_repeat))
            click(context.getString(R.string.action_save))
            click(context.getString(R.string.flavor_sweetness))
            click(context.getString(R.string.filter_apply))
            check(saved.await(3, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    @Test
    fun dailyChoiceAndStatistics() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val sample = Tea(id = "daily", nameRu = "Дянь Хун", type = TeaType.BLACK,
            inventory = Inventory(TeaStatus.AVAILABLE, 150000, 12000, 50000))
        val step = mutableStateOf(0)
        val done = CountDownLatch(2)
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    TeaTiersTheme {
                        if (step.value == 0) com.macsia.teatiers.ui.board.TodayCard(
                            com.macsia.teatiers.viewmodel.dailySelection(listOf(sample)), emptyList(),
                            { id, brew -> if (brew && id == sample.id) step.value = 1 }, {}, { filter, _ ->
                                if (filter.ranges[FlavorDimension.SWEETNESS] == 3..5 &&
                                    filter.status == TeaStatus.AVAILABLE) done.countDown()
                            },
                        ) else com.macsia.teatiers.ui.board.StatisticsDialog(
                            com.macsia.teatiers.viewmodel.summarize(listOf(sample)), {},
                        ) { if (it.status == TeaStatus.AVAILABLE) done.countDown() }
                    }
                }
            }
            click(context.getString(R.string.daily_try))
            click(context.getString(R.string.daily_find))
            click(context.getString(R.string.flavor_sweetness))
            click(context.getString(R.string.filter_apply))
            click(context.getString(R.string.quick_brew))
            click(context.getString(R.string.stock_available))
            check(done.await(3, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    @Test
    fun overviewAndRankedResults() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateDrill") == "true")
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val red = Tea(id = "red", nameRu = "Дянь Хун", nameZh = "滇紅茶", pinyin = "diān hóng chá", type = TeaType.BLACK)
        val green = Tea(id = "green", nameRu = "Лунцзин", type = TeaType.GREEN)
        val board = BoardUiState("Sample", listOf(TierWithPlacements(Tier("s", "S", 0), listOf(Placement("1", red)))),
            listOf(Placement("2", green)))
        val searching = mutableStateOf(false)
        val opened = CountDownLatch(1)
        val unplaced = CountDownLatch(1)
        val state = MyTeasUiState(items = listOf(MyTeaItem(red, 2), MyTeaItem(green, 0)),
            typeCounts = mapOf(TeaType.GREEN to 1, TeaType.BLACK to 1), unplacedCount = 1, totalCount = 2,
            collectionEmpty = false, loading = false)
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    TeaTiersTheme {
                        Surface(modifier = Modifier.fillMaxSize()) {
                            CollectionList(state, {}, {}, {}, { unplaced.countDown() }, {})
                        }
                        if (searching.value) BoardSearchDialog(board, { if (it == red.id) opened.countDown() }, {})
                    }
                }
            }
            val chip = context.getString(R.string.my_teas_count, context.getString(R.string.my_teas_no_board), 1)
            awaitNode(chip) { it.text?.contains(chip) == true }
            click(chip)
            check(unplaced.await(2, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { searching.value = true }
            val empty = context.getString(R.string.board_search_empty)
            enter("absent")
            awaitNode("no results") { it.text?.contains(empty) == true }
            enter("dianhong")
            val tier = context.getString(R.string.board_search_tier, "S")
            awaitNode(tier) { it.text?.contains(tier) == true }
            click("Дянь Хун")
            check(opened.await(2, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }
}
