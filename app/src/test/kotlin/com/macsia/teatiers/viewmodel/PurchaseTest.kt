package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.data.db.toEntities
import com.macsia.teatiers.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class PurchaseTest {
    private val source = OzonProduct("Улун", "123")
    private val tea = source.sample("Улун", TeaType.OOLONG, null, false).copy(id = "a")

    @Test fun shareKeepsOnlyOzonProductLinks() {
        assertEquals(source, sharedOzon("Улун https://www.ozon.ru/product/tea-123/?utm_source=abc"))
        assertEquals("https://ozon.ru/t/Ab_c", sharedOzon("https://ozon.ru/t/Ab_c")?.link)
        listOf("http://ozon.ru/product/123", "https://ozon.ru@evil.org/product/123",
            "https://ozon.ru/my/orderlist", "https://fakeozon.ru/t/a", "https://ozon.ru/t/a https://evil.org",
        ).forEach { assertNull(sharedOzon(it)) }
        assertEquals(source.key, source.copy(title = "Новое название").key)
        assertNotEquals(source.key, source.copy(sku = "456").key)
    }

    @Test fun historyDoesNotCloneDecisionsOrMergeHomonyms() {
        val old = tea.copy(buyAgain = true, inventory = Inventory(TeaStatus.AVAILABLE, paidKopecks = 100))
        val next = old.newPack(Inventory())
        val third = next.newPack(Inventory())
        assertEquals(2, third.packHistory(listOf(old, next, tea.copy(id = "unrelated"))).size)
        assertNull(next.receiptKey)
        assertFalse(next.buyAgain)
        assertNull(next.inventory.paidKopecks)
        assertNull(tea.inventory.status)
        assertEquals(tea.toEntities().purchases.last().id, tea.copy(id = "b").toEntities().purchases.last().id)
    }

    @Test fun similarityNeedsTwoExplicitScoresAndAnotherSeries() {
        val profile = listOf(FlavorScore(FlavorDimension.BITTERNESS, 0), FlavorScore(FlavorDimension.FLORAL, 4))
        val loved = tea.copy(flavor = profile, tastings = listOf(Tasting("t", 1, 4, "", "")))
        val candidate = tea.copy(id = "b", inventory = Inventory(TeaStatus.AVAILABLE), flavor = profile)
        val rows = listOf(loved, candidate, candidate.copy(id = "c", flavor = profile.take(1)),
            candidate.copy(id = "d", firstPackId = "a"), candidate.copy(id = "e", inventory = Inventory()))
        assertEquals(mapOf("b" to loved), dailySelection(rows).similar)
        assertTrue(TeaFilters(tasting = TastingFilter.REORDER).matches(tea.copy(buyAgain = true)))
    }

    @Test fun omitOnlyUnverifiedWeight() {
        val card = ScannedCard("Улун", "", TeaType.OOLONG, weight = "50 г", checkWeight = true)
        val clean = card.withoutUncertainWeight()
        assertTrue(clean.ready)
        assertNull(clean.applyTo(AddTeaForm()).reviewedPackMg)
        assertEquals("", clean.applyTo(AddTeaForm()).notes)
        assertFalse(card.copy(conflicts = mapOf(ScanField.NAME to emptyList())).withoutUncertainWeight().ready)
        assertEquals("50 г", card.copy(checkWeight = false).withoutUncertainWeight().weight)
    }
}
