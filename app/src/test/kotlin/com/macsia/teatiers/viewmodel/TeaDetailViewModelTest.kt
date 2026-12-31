package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.data.repository.CatalogDetailResult
import com.macsia.teatiers.data.repository.CatalogRepository
import com.macsia.teatiers.data.repository.TeaBoardRepository
import com.macsia.teatiers.data.repository.TeaEnrichmentManager
import com.macsia.teatiers.domain.model.CatalogProvenance
import com.macsia.teatiers.domain.model.CatalogTeaDetail
import com.macsia.teatiers.domain.model.FlavorDimension
import com.macsia.teatiers.domain.model.FlavorScore
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaType
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TeaDetailViewModelTest {

    private val repository = mockk<TeaBoardRepository>()
    private val catalog = mockk<CatalogRepository>()
    private val enrichmentManager = mockk<TeaEnrichmentManager>(relaxed = true)
    private val mainDispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        every { repository.boards } returns MutableStateFlow(emptyList())
        every { repository.allTeas } returns MutableStateFlow(emptyList())
    }

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun tea(catalogTeaId: Long?, flavor: List<FlavorScore> = emptyList()) =
        Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN, flavor = flavor, catalogTeaId = catalogTeaId)

    private fun referenceDetail(vararg flavors: FlavorScore) = CatalogDetailResult.Loaded(
        CatalogTeaDetail(
            id = 5, type = TeaType.GREEN, originCountry = null, region = null, cultivar = null,
            oxidationMin = null, oxidationMax = null, brand = null, image = null,
            names = emptyList(), descriptions = emptyList(), flavors = flavors.toList(),
            provenance = CatalogProvenance("curated", null, null, "verified", null),
        ),
    )

    @Test
    fun `reference flavors are fetched for a catalog-linked tea`() = runTest {
        every { repository.observeTea("t1") } returns MutableStateFlow(tea(catalogTeaId = 5))
        coEvery { catalog.detail(5) } returns referenceDetail(FlavorScore(FlavorDimension.GRASSY, 4))
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("t1")

        backgroundScope.launch { vm.referenceFlavors.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(FlavorScore(FlavorDimension.GRASSY, 4)), vm.referenceFlavors.value)
    }

    @Test
    fun `no catalog lookup for an unlinked tea`() = runTest {
        every { repository.observeTea("t1") } returns MutableStateFlow(tea(catalogTeaId = null))
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("t1")

        backgroundScope.launch { vm.referenceFlavors.collect {} }
        advanceUntilIdle()

        assertTrue(vm.referenceFlavors.value.isEmpty())
        coVerify(exactly = 0) { catalog.detail(any()) }
    }

    @Test
    fun `uiState resolves to Loaded for an existing tea`() = runTest {
        every { repository.observeTea("t1") } returns MutableStateFlow(tea(catalogTeaId = null))
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("t1")

        backgroundScope.launch { vm.uiState.collect {} }
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state is TeaDetailUiState.Loaded)
        assertEquals("t1", (state as TeaDetailUiState.Loaded).tea.id)
    }

    @Test
    fun readErrorIsNotMissingAndRetryLoadsSameTea() = runTest {
        every { repository.observeTea("t1") } returns kotlinx.coroutines.flow.flow { error("read failed") }
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("t1")
        backgroundScope.launch { vm.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(TeaDetailUiState.ReadError, vm.uiState.value)
        every { repository.observeTea("t1") } returns MutableStateFlow(tea(catalogTeaId = null))
        vm.retryRead()
        advanceUntilIdle()
        assertTrue(vm.uiState.value is TeaDetailUiState.Loaded)
    }

    @Test
    fun `uiState resolves to NotFound when the tea is missing`() = runTest {
        every { repository.observeTea("gone") } returns MutableStateFlow(null)
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("gone")

        backgroundScope.launch { vm.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(TeaDetailUiState.NotFound, vm.uiState.value)
    }

    @Test
    fun `useReferenceAsMyRating copies the reference profile into the user tea via a flavor-only write`() = runTest {
        val reference = listOf(FlavorScore(FlavorDimension.GRASSY, 4), FlavorScore(FlavorDimension.UMAMI, 3))
        every { repository.observeTea("t1") } returns MutableStateFlow(tea(catalogTeaId = 5))
        coEvery { catalog.detail(5) } returns referenceDetail(*reference.toTypedArray())
        coEvery { repository.updateFlavor(any(), any()) } just Runs
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("t1")
        backgroundScope.launch { vm.referenceFlavors.collect {} }
        advanceUntilIdle()

        vm.useReferenceAsMyRating()
        advanceUntilIdle()

        // UX2-P0-2 regression: must go through the narrow flavor-only write, never the whole-row updateTea
        // (which would round-trip a possibly-stale tea.value snapshot and could clobber a concurrent edit).
        coVerify(exactly = 1) { repository.updateFlavor("t1", reference) }
        coVerify(exactly = 0) { repository.updateTea(any(), any(), any()) }
    }

    @Test
    fun `retryEnrichment re-dispatches the bound tea when it is not already in flight (UX3-P1-4)`() = runTest {
        every { repository.observeTea("t1") } returns MutableStateFlow(tea(catalogTeaId = null))
        every { enrichmentManager.isInFlight("t1") } returns false
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("t1")
        advanceUntilIdle()

        vm.retryEnrichment()

        verify(exactly = 1) { enrichmentManager.retry("t1") }
    }

    @Test
    fun `addToBoard places the shown tea on the chosen board (UX3-P1-1)`() = runTest {
        every { repository.observeTea("t1") } returns MutableStateFlow(tea(catalogTeaId = null))
        coEvery { repository.placeExistingTeaOnBoard("b", "t1") } returns true
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("t1")
        advanceUntilIdle()

        vm.addToBoard("b")
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.placeExistingTeaOnBoard("b", "t1") }
    }

    @Test
    fun `retryEnrichment skips a redundant tap while a resolve is already in flight`() = runTest {
        every { repository.observeTea("t1") } returns MutableStateFlow(tea(catalogTeaId = null))
        every { enrichmentManager.isInFlight("t1") } returns true
        val vm = TeaDetailViewModel(repository, catalog, enrichmentManager)
        vm.bind("t1")
        advanceUntilIdle()

        vm.retryEnrichment()

        verify(exactly = 0) { enrichmentManager.retry(any()) }
    }
}
