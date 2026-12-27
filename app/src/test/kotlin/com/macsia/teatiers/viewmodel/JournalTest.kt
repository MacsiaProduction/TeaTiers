package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.data.backup.toBundle
import com.macsia.teatiers.data.backup.toSeedEntities
import com.macsia.teatiers.data.backup.validateJournal
import com.macsia.teatiers.data.db.toSeedEntities
import com.macsia.teatiers.domain.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JournalTest {
    private val first = Tasting("a", 100, 4, "90 °C", "Мёд")
    private val stock = Inventory(TeaStatus.AVAILABLE, 150000, 50125, 100000)
    private val tea = Tea(
        id = "1", nameZh = "滇红茶", type = TeaType.BLACK, inventory = stock,
        flavor = listOf(FlavorScore(FlavorDimension.SWEETNESS, 4), FlavorScore(FlavorDimension.BITTERNESS, 1)),
        tastings = listOf(first, first.copy(id = "b", tastedAt = 123, rating = 5)),
    )

    @Test
    fun stockUseChecksBalanceAndFinishesExactlyOnce() {
        val partial = StockUse(50125, 5125).applyTo(stock)
        assertEquals(45000L, partial.remainingMg)
        assertEquals(stock.per100g, partial.per100g)
        assertEquals(TeaStatus.FINISHED, StockUse(45000, 45000).applyTo(partial).status)
        assertThrows(IllegalStateException::class.java) { StockUse(50125, 5125).applyTo(partial) }
        for (invalid in listOf(0L, -1L, 50126L)) {
            assertThrows(IllegalArgumentException::class.java) { StockUse(50125, invalid) }
        }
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
        assertEquals(50125L, stats.remainingMg)
        assertEquals(2, stats.statusCounts[null])
        assertNull(summarize(listOf(noRating)).remainingMg)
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
