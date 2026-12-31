package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.data.backup.toBundle
import com.macsia.teatiers.data.backup.toSeedEntities
import com.macsia.teatiers.data.backup.validateJournal
import com.macsia.teatiers.data.db.toSeedEntities
import com.macsia.teatiers.domain.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JournalTest {
    private fun Tea.journalExcerpt(query: String) = journalMatches(query).firstOrNull()?.excerpt

    private val first = Tasting("a", 100, 4, "90 °C", "Мёд")
    private val stock = Inventory(TeaStatus.AVAILABLE, 150000, 50125, 100000)
    private val tea = Tea(
        id = "1", nameZh = "滇红茶", type = TeaType.BLACK, inventory = stock,
        flavor = listOf(FlavorScore(FlavorDimension.SWEETNESS, 4), FlavorScore(FlavorDimension.BITTERNESS, 1)),
        tastings = listOf(first, first.copy(id = "b", tastedAt = 123, rating = 5)),
    )

    @Test
    fun labelOnlyPrefillsReviewedMassAndRecognizedBrewDirections() {
        val scan = ScannedCard("Улун", "", TeaType.OOLONG, "150克", temperature = "95 °C",
            time = "2 мин", dose = "5 г")
        val sample = scan.applyTo(AddTeaForm()).toTea()
        assertEquals(150000L, sample.inventory.initialMg)
        assertNull(sample.inventory.remainingMg)
        assertEquals("95 °C · 2 мин · 5 г", sample.labelRecipe())
        assertEquals(120, brewSeconds(checkNotNull(sample.labelRecipe())))
        assertEquals(5, brewSeconds("5秒"))
        assertEquals(240, brewSeconds("4–5 минут"))
        assertNull(brewSeconds("2025 г · 30 г"))
        assertNull(scan.copy(checkWeight = true).applyTo(AddTeaForm()).toTea().inventory.initialMg)
        assertEquals(12500L, packMilligrams("12,5 г"))
        listOf("0 г", "5 г на 100 мл", "150", "20 bags", "150克?").forEach { assertNull(packMilligrams(it)) }
    }

    @Test
    fun repeatedPurchaseDoesNotCopyPrivateHistoryOrSpend() {
        val pack = tea.newPack(Inventory(TeaStatus.AVAILABLE, 50000, 50000))
        assertNotEquals(tea.id, pack.id)
        assertTrue(pack.tastings.isEmpty() && pack.flavor.isEmpty())
        assertNull(pack.inventory.paidKopecks)
        assertEquals(tea.nameZh, pack.nameZh)
        assertEquals(50125L, tea.inventory.remainingMg)
    }

    @Test
    fun explicitZeroSurvivesEditingAndUnratedStaysUnknown() {
        val zero = tea.copy(flavor = listOf(FlavorScore(FlavorDimension.BITTERNESS, 0)))
        val filter = TeaFilters(ranges = mapOf(FlavorDimension.BITTERNESS to 0..1))
        assertTrue(filter.matches(zero.toForm().toTea()))
        assertFalse(filter.matches(zero.copy(flavor = emptyList()).toForm().toTea()))
    }

    @Test
    fun homeAndStatisticsExcludeMissingMeasurements() {
        val fresh = tea.copy(id = "fresh", inventory = Inventory(TeaStatus.AVAILABLE), tastings = emptyList())
        val unknown = tea.copy(id = "missing", flavor = emptyList(), inventory = Inventory())
        val done = tea.copy(id = "done", inventory = Inventory(TeaStatus.FINISHED, remainingMg = 0L))
        val all = listOf(tea, fresh, unknown, done)
        val today = dailySelection(all)
        assertEquals(listOf(fresh, tea), today.options(null))
        assertEquals(listOf(tea), today.options(TastingFilter.FAVORITES))
        val stats = summarize(all)
        assertEquals(3, stats.favoriteCount)
        assertEquals(2, stats.measured[FlavorDimension.SWEETNESS])
    }

    @Test
    fun journalShowsTheOldEntryAndSingleChineseCharacter() {
        val old = first.copy(id = "old", note = "茶 и мёд")
        val sample = tea.copy(tastings = List(3) { first.copy(id = it.toString(), note = "Цветы") } + old)
        assertEquals(old, sample.journalMatches("茶").single().entry)
        assertEquals(old, sample.journalMatches("мед").single().entry)
        assertEquals(4, sample.journalMatches("мед цветы").size)
    }

    @Test
    fun availabilityIsExplicitAndOldBalancesNeverBlockAnEdit() {
        val old = stock.copy(status = null)
        assertTrue(dailySelection(listOf(tea.copy(inventory = old))).ready.isEmpty())
        assertEquals(50125L, old.editPurchase(null, 150000, 10).remainingMg)
        assertNull(old.editPurchase(TeaStatus.AVAILABLE, 20000, 10).remainingMg)
        assertNull(old.editPurchase(TeaStatus.WANTED, null, null).remainingMg)
        val done = old.editPurchase(TeaStatus.FINISHED, null, null)
        assertEquals(0L, done.remainingMg)
        assertNull(done.editPurchase(TeaStatus.AVAILABLE, null, null).remainingMg)
        assertEquals("90 °C", tea.copy(notes = "90 °C · личная заметка").newPack(Inventory()).notes)
    }

    @Test
    fun dailyFiltersAndSortsUseMeasuredValuesWithUnknownsLast() {
        val untried = tea.copy(id = "2", nameRu = "А", inventory = Inventory(), tastings = emptyList())
        val recent = tea.copy(id = "3", inventory = stock.copy(paidKopecks = 0),
            tastings = listOf(first.copy(tastedAt = 500, rating = 2, brewing = "95 °C"), first.copy(rating = 5)))
        val teas = listOf(untried, tea, recent)
        assertEquals(4.5, tea.averageRating())
        assertNull(untried.averageRating())
        assertEquals("95 °C", recent.latestRecipe())
        assertEquals(listOf(tea, recent, untried), filterMyTeas(teas, "", null, MyTeasSortOption.RATING))
        for (sort in listOf(MyTeasSortOption.LAST_TASTED, MyTeasSortOption.PRICE)) {
            assertEquals(listOf(recent, tea, untried), filterMyTeas(teas, "", null, sort))
        }
        val favorites = TeaFilters(status = TeaStatus.AVAILABLE, tasting = TastingFilter.FAVORITES)
        assertEquals(2, favorites.count)
        assertEquals(listOf(tea), teas.filter(favorites::matches))
        assertEquals(listOf(untried), teas.filter(TeaFilters(tasting = TastingFilter.UNRATED)::matches))
    }

    @Test
    fun searchShowsMatchingHistoryEvenWhenTheNoteIsLong() {
        val sample = tea.copy(notes = "Заметка ".repeat(120) + "Сухофрукты и мёд")
        assertTrue(sample.matchesQuery("мед 90"))
        assertTrue(sample.journalExcerpt("сухофрукты")?.contains("Сухофрукты") == true)
        assertEquals("90 °C", sample.journalExcerpt("90"))
        assertNull(sample.journalExcerpt(""))
        assertNull(sample.journalExcerpt("Юньнань"))
    }

    @Test
    fun decimalsAndPriceUseInitialWeight() {
        assertEquals(50125L, parseUnits("50,125", 3))
        assertEquals("50,125", 50125L.units(3))
        assertEquals(100000L, parseUnits("1000.00", 2))
        assertEquals(66667L, stock.per100g)
        assertEquals(66667L, stock.copy(remainingMg = 1).per100g)
        assertNull(stock.copy(initialMg = null).per100g)
        assertNull(parseUnits(" ", 2))
        for (invalid in listOf("-2", "1.001", "4e2", "1,2.1", "NaN", "1.")) {
            assertThrows(IllegalArgumentException::class.java) { parseUnits(invalid, 2) }
        }
        assertThrows(IllegalArgumentException::class.java) { stock.copy(remainingMg = 150001) }
        assertThrows(IllegalArgumentException::class.java) { stock.copy(initialMg = 0) }
        assertThrows(IllegalArgumentException::class.java) { stock.copy(status = TeaStatus.WANTED) }
        assertThrows(IllegalArgumentException::class.java) { stock.copy(status = TeaStatus.FINISHED) }
    }

    @Test
    fun favoriteNotesCountEachTeaOnceAndExcludeUnratedSamples() {
        val noRating = tea.copy(id = "2", inventory = Inventory(), tastings = emptyList())
        val low = noRating.copy(id = "3", tastings = listOf(first.copy(id = "low", rating = 2)))
        val stats = summarize(listOf(tea, noRating, low))
        assertEquals(3, stats.sessions)
        assertEquals(2, stats.rated)
        assertEquals(1, stats.favoriteCount)
        assertEquals(listOf(FlavorDimension.SWEETNESS to 1), stats.favoriteFlavors)
        assertEquals(100000L, stats.paidKopecks)
        assertEquals(2, stats.statusCounts[null])
    }

    @Test
    fun filtersCombineStatusAndOnlyExplicitFlavorMeasurements() {
        val f = TeaFilters(TeaStatus.AVAILABLE, mapOf(
            FlavorDimension.SWEETNESS to 3..5, FlavorDimension.BITTERNESS to 0..1))
        assertTrue(f.matches(tea))
        assertFalse(f.matches(tea.copy(flavor = tea.flavor.take(1))))
        assertFalse(f.matches(tea.copy(inventory = Inventory())))
        assertFalse(f.matches(tea.copy(flavor = tea.flavor.map { it.copy(intensity = 3) })))
        assertEquals(listOf(tea), filterMyTeas(listOf(tea), "мёд 90", null))
    }

    @Test
    fun backupPreservesHistoryOnceAcrossTwoBoardsAndRejectsBadJournal() {
        val rows = listOf("one", "two").map {
            Board(it, it, emptyList(), emptyMap(), listOf(Placement(it, tea)))
        }.toSeedEntities()
        val bundle = rows.toBundle(123, "test")
        bundle.validateJournal()
        assertEquals(2, bundle.tastings.size)
        assertEquals(rows, bundle.toSeedEntities(emptyMap()))
        val entry = bundle.tastings.first()
        for (invalid in listOf(
            bundle.copy(tastings = listOf(entry, entry)),
            bundle.copy(tastings = listOf(entry.copy(teaId = "missing"))),
            bundle.copy(tastings = listOf(entry.copy(rating = 0))),
            bundle.copy(formatVersion = 2),
        )) assertThrows(IllegalArgumentException::class.java) { invalid.validateJournal() }
    }
}
