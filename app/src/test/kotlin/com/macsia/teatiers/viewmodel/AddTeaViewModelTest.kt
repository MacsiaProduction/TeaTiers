package com.macsia.teatiers.viewmodel

import android.net.Uri
import app.cash.turbine.test
import com.macsia.teatiers.R
import com.macsia.teatiers.data.photos.ImageReader
import com.macsia.teatiers.data.repository.AddPhotoResult
import com.macsia.teatiers.data.repository.AddedTea
import com.macsia.teatiers.data.repository.CatalogDetailResult
import com.macsia.teatiers.data.repository.CatalogRepository
import com.macsia.teatiers.data.repository.CatalogSearchResult
import com.macsia.teatiers.data.repository.OcrResult
import com.macsia.teatiers.data.repository.TeaBoardRepository
import com.macsia.teatiers.data.repository.TeaEnrichmentManager
import com.macsia.teatiers.domain.model.Board
import com.macsia.teatiers.domain.model.CatalogName
import com.macsia.teatiers.domain.model.CatalogProvenance
import com.macsia.teatiers.domain.model.CatalogTea
import com.macsia.teatiers.domain.model.CatalogTeaDetail
import com.macsia.teatiers.domain.model.FlavorDimension
import com.macsia.teatiers.domain.model.FlavorScore
import com.macsia.teatiers.domain.model.PurchaseLocation
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaPhoto
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.domain.model.Tier
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AddTeaViewModelTest {

    private val board = Board(
        id = "b",
        name = "B",
        // out of order on purpose: the picker must show tiers sorted by position
        tiers = listOf(Tier("a", "A", 1), Tier("s", "S", 0)),
        placements = mapOf("s" to emptyList(), "a" to emptyList()),
        unranked = emptyList(),
    )

    private val repository = mockk<TeaBoardRepository>()
    private val catalogRepository = mockk<CatalogRepository>()

    // Background enrichment is fire-and-forget; these tests only assert it is dispatched (or not).
    private val enrichmentManager = mockk<TeaEnrichmentManager>(relaxed = true)

    private val imageReader = mockk<ImageReader>()

    // Shared scheduler between Main and the catalog tests so `debounce` virtual time advances.
    private val mainDispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        every { repository.boards } returns MutableStateFlow(listOf(board))
        // Default for any code path that calls placementCountForTea(teaId) (e.g. bind on edit).
        coEvery { repository.placementCountForTea(any()) } returns 1
        // Default: catalog search returns nothing unless a test overrides it. Only fires when a
        // subscriber collects catalogSearch and the query is long enough.
        coEvery { catalogRepository.search(any(), any(), any()) } returns
            CatalogSearchResult.Loaded(emptyList(), fromCache = false)
        // Default: the image reader yields some bytes; scan tests override the repo's OCR outcome.
        coEvery { catalogRepository.suggestNames(any(), any()) } returns emptyList()
        coEvery { catalogRepository.cachedChineseName(any()) } returns null
        coEvery { imageReader.read(any()) } returns byteArrayOf(1, 2, 3)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `tiers expose the bound board's tiers sorted by position`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.tiers.test {
            viewModel.bind(boardId = "b")
            // the StateFlow starts empty; wait for the first emission carrying the bound tiers
            var tiers = awaitItem()
            while (tiers.isEmpty()) tiers = awaitItem()
            assertEquals(listOf("s", "a"), tiers.map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `submit persists the mapped tea and notifies on success`() = runTest {
        coEvery { repository.addTea(any(), any(), any()) } returns AddedTea("tea-1", created = true)
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameRu = "Да Хун Пао", tierId = "a") }

        var saved = false
        viewModel.submit { saved = true }
        advanceUntilIdle()

        assertTrue(saved)
        coVerify(exactly = 1) {
            repository.addTea(eq("b"), match { it.nameRu == "Да Хун Пао" }, eq("a"))
        }
    }

    @Test
    fun `submit dispatches background enrichment for a newly created tea`() = runTest {
        coEvery { repository.addTea(any(), any(), any()) } returns AddedTea("tea-1", created = true)
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameRu = "Лунцзин") }

        viewModel.submit { }
        advanceUntilIdle()

        verify(exactly = 1) { enrichmentManager.enrich(eq("tea-1"), any(), any()) }
    }

    @Test
    fun `submit forwards a pasted source description to enrichment, trimmed`() = runTest {
        coEvery { repository.addTea(any(), any(), any()) } returns AddedTea("tea-1", created = true)
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameRu = "Лунцзин", sourceText = "  Высокогорный улун, мёд и орхидея  ") }

        viewModel.submit { }
        advanceUntilIdle()

        verify(exactly = 1) {
            enrichmentManager.enrich(eq("tea-1"), any(), eq("Высокогорный улун, мёд и орхидея"))
        }
    }

    @Test
    fun `submit passes null source text when the blurb is blank`() = runTest {
        coEvery { repository.addTea(any(), any(), any()) } returns AddedTea("tea-1", created = true)
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameRu = "Лунцзин", sourceText = "   ") }

        viewModel.submit { }
        advanceUntilIdle()

        verify(exactly = 1) { enrichmentManager.enrich(eq("tea-1"), any(), isNull()) }
    }

    @Test
    fun `submit does not enrich a reused existing tea (created is false)`() = runTest {
        coEvery { repository.addTea(any(), any(), any()) } returns AddedTea("tea-1", created = false)
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameRu = "Лунцзин") }

        viewModel.submit { }
        advanceUntilIdle()

        verify(exactly = 0) { enrichmentManager.enrich(any(), any(), any()) }
    }

    @Test
    fun `duplicateNameHint turns on for a same-name custom add (UX3-P0-1)`() = runTest {
        coEvery { repository.wouldDuplicateName(any()) } returns true
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")

        viewModel.duplicateNameHint.test {
            assertFalse(awaitItem()) // blank form -> no hint
            viewModel.update { it.copy(nameRu = "Лунцзин") }
            advanceTimeBy(CATALOG_SEARCH_DEBOUNCE_MS + 1)
            assertTrue(awaitItem()) // repository flags the name -> hint on
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `duplicateNameHint stays off for a forceNew add-another even on a name match`() = runTest {
        // The repository would flag a duplicate, but "add another sample" is a deliberate new sample —
        // the ViewModel must gate the hint off (never even asks the repository).
        coEvery { repository.wouldDuplicateName(any()) } returns true
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b", forceNew = true)

        viewModel.duplicateNameHint.test {
            assertFalse(awaitItem()) // blank form
            viewModel.update { it.copy(nameRu = "Лунцзин") }
            advanceTimeBy(CATALOG_SEARCH_DEBOUNCE_MS + 1)
            expectNoEvents() // forceNew suppresses the hint; it never flips true
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `formLoading gates the edit form until the tea resolves, then clears (UX3-P2-4)`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { repository.tea("t1") } coAnswers { gate.await(); Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN) }
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.bind(teaId = "t1")
        assertTrue(viewModel.formLoading.value) // edit mode: loading until the async tea load resolves

        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.formLoading.value)
    }

    @Test
    fun `formLoading is false in add mode (nothing to load)`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        assertFalse(viewModel.formLoading.value)
    }

    @Test
    fun `a stale edit-load from a superseded bind does not overwrite the current form (final review)`() = runTest {
        val gate1 = CompletableDeferred<Unit>()
        var calls = 0
        // First bind's load (for t1) is slow/gated; a second bind to the SAME id resolves fast.
        coEvery { repository.tea("t1") } coAnswers {
            calls++
            if (calls == 1) gate1.await()
            Tea(id = "t1", nameRu = "Старое имя", type = TeaType.GREEN)
        }
        coEvery { repository.placementCountForTea("t1") } returns 1
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.bind(teaId = "t1", entryToken = "e1") // load#1 starts, gated
        viewModel.bind(teaId = "t1", entryToken = "e2") // supersedes; load#2 resolves immediately
        advanceUntilIdle()
        // load#2 applied the loaded name; the user then edits it.
        viewModel.update { it.copy(nameRu = "Моё редактирование") }

        gate1.complete(Unit) // the STALE load#1 (same teaId, old token) now resumes
        advanceUntilIdle()

        // The token guard drops the stale load, so the user's edit survives (teaId alone wouldn't catch it).
        assertEquals("Моё редактирование", viewModel.form.value.nameRu)
    }

    @Test
    fun `formLoading clears even when the edit-mode load throws, never stranding a spinner`() = runTest {
        coEvery { repository.tea("t1") } throws RuntimeException("db read failed")
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.bind(teaId = "t1")
        advanceUntilIdle()

        assertFalse(viewModel.formLoading.value) // a Room error leaves a navigable blank form, not a spinner
    }

    @Test
    fun `picking a catalog tea carries its id and skips background enrichment`() = runTest {
        coEvery { repository.addTea(any(), any(), any()) } returns AddedTea("tea-1", created = true)
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.pickCatalogTea(
            CatalogTea(
                id = 55L, type = TeaType.GREEN, originCountry = null, brand = null,
                verificationStatus = "verified", names = listOf(CatalogName("ru", "Лунцзин", true)),
            ),
        )

        viewModel.submit { }
        advanceUntilIdle()

        // The catalog id rides into the saved tea, and a catalog-linked tea is not re-resolved.
        coVerify(exactly = 1) { repository.addTea(eq("b"), match { it.catalogTeaId == 55L }, any()) }
        verify(exactly = 0) { enrichmentManager.enrich(any(), any(), any()) }
    }

    @Test
    fun `submit ignores a second tap while the first save is in flight (UX-P0-1)`() = runTest {
        // A double-tap on Save must not launch a second insert while the first is in flight — that races
        // the resolve-or-create dedup and can create a duplicate tea. Hold the first save open on a gate
        // so the second tap arrives while isSaving is still true.
        val gate = CompletableDeferred<Unit>()
        coEvery { repository.addTea(any(), any(), any()) } coAnswers {
            gate.await()
            AddedTea("tea-1", created = true)
        }
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameRu = "Да Хун Пао") }

        viewModel.submit { }
        assertTrue(viewModel.isSaving.value)
        viewModel.submit { } // guard: isSaving is true, so this returns without launching
        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.addTea(any(), any(), any()) }
        assertFalse(viewModel.isSaving.value) // reset after completion
    }

    @Test
    fun `submit is a no-op when the ru name is blank`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")

        var saved = false
        viewModel.submit { saved = true }
        advanceUntilIdle()

        assertFalse(saved)
        coVerify(exactly = 0) { repository.addTea(any(), any(), any()) }
    }

    @Test
    fun `submit is a no-op when no board is bound (add flow)`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        // Add flow with no boardId means we cannot place anywhere — submit must bail.
        viewModel.update { it.copy(nameRu = "Чай") }

        var saved = false
        viewModel.submit { saved = true }
        advanceUntilIdle()

        assertFalse(saved)
        coVerify(exactly = 0) { repository.addTea(any(), any(), any()) }
    }

    @Test
    fun `purchase helpers add update and remove drafts`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")

        viewModel.addPurchase()
        viewModel.addPurchase()
        viewModel.updatePurchase(0) { it.copy(kind = PurchaseKind.MARKETPLACE, url = "https://shop") }
        viewModel.updatePurchase(1) { it.copy(text = "Рынок") }
        viewModel.removePurchase(0)

        val purchases = viewModel.form.value.purchases
        assertEquals(1, purchases.size)
        assertEquals(PurchaseKind.TEXT, purchases[0].kind)
        assertEquals("Рынок", purchases[0].text)
    }

    @Test
    fun `purchase helpers ignore out-of-range indices`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")

        viewModel.removePurchase(5)
        viewModel.updatePurchase(7) { it.copy(text = "noop") }

        assertTrue(viewModel.form.value.purchases.isEmpty())
    }

    @Test
    fun `re-bind with the same entry token preserves the in-progress form (N5)`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b", entryToken = "tok-1")
        viewModel.update { it.copy(nameRu = "Да Хун Пао", notes = "в процессе") }

        // A rotation re-fires bind() with the SAME token (the ViewModel survived) — must not wipe it.
        viewModel.bind(boardId = "b", entryToken = "tok-1")

        assertEquals("Да Хун Пао", viewModel.form.value.nameRu)
        assertEquals("в процессе", viewModel.form.value.notes)
    }

    @Test
    fun `re-bind with a new entry token resets the form (N5)`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b", entryToken = "tok-1")
        viewModel.update { it.copy(nameRu = "Да Хун Пао") }

        // A genuinely new Add entry brings a fresh token and starts clean.
        viewModel.bind(boardId = "b", entryToken = "tok-2")

        assertEquals("", viewModel.form.value.nameRu)
    }

    @Test
    fun `bind in edit mode prefills the form from the user-tea`() = runTest {
        val tea = Tea(
            id = "t1",
            nameRu = "Да Хун Пао",
            type = TeaType.OOLONG,
            origin = "Уишань",
            flavor = listOf(FlavorScore(FlavorDimension.ROASTED, 5)),
            notes = "после обеда",
            purchaseLocations = listOf(PurchaseLocation.FreeText("Рынок", "поездка")),
        )
        coEvery { repository.tea(eq("t1")) } returns tea
        coEvery { repository.placementCountForTea(eq("t1")) } returns 1
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.bind(teaId = "t1")
        advanceUntilIdle()

        val form = viewModel.form.value
        assertEquals("Да Хун Пао", form.nameRu)
        assertEquals(TeaType.OOLONG, form.type)
        assertEquals(mapOf(FlavorDimension.ROASTED to 5), form.flavors)
        assertEquals(1, form.purchases.size)
        assertEquals("Рынок", form.purchases[0].text)
        assertEquals("t1", viewModel.editingTeaId.value)
        assertEquals(1, viewModel.placementCount.value)
    }

    @Test
    fun `placementCount is exposed for the ripple caption`() = runTest {
        val tea = Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN)
        coEvery { repository.tea(eq("t1")) } returns tea
        coEvery { repository.placementCountForTea(eq("t1")) } returns 3
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.bind(teaId = "t1")
        advanceUntilIdle()

        assertEquals(3, viewModel.placementCount.value)
    }

    @Test
    fun `submit in edit mode calls updateTea (no boardId), not addTea`() = runTest {
        val tea = Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN)
        coEvery { repository.tea(eq("t1")) } returns tea
        coEvery { repository.placementCountForTea(eq("t1")) } returns 2
        coEvery { repository.updateTea(any(), any(), any()) } just Runs
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(teaId = "t1")
        advanceUntilIdle()
        viewModel.update { it.copy(nameRu = "Новый чай", notes = "обновлено") }

        var saved = false
        viewModel.submit { saved = true }
        advanceUntilIdle()

        assertTrue(saved)
        coVerify(exactly = 1) {
            // UX2-P0-1 regression: the as-loaded pristine snapshot must be threaded through as `original`
            // so the DAO can tell a deliberate user edit from a field an enrichment patch filled in later.
            repository.updateTea(
                eq("t1"),
                match { it.nameRu == "Новый чай" && it.notes == "обновлено" },
                match { it.nameRu == "Чай" },
            )
        }
        coVerify(exactly = 0) { repository.addTea(any(), any(), any()) }
    }

    @Test
    fun `bind clears the form when re-binding to a fresh add flow`() = runTest {
        val tea = Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN, notes = "заметка")
        coEvery { repository.tea(eq("t1")) } returns tea
        coEvery { repository.placementCountForTea(eq("t1")) } returns 1
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(teaId = "t1")
        advanceUntilIdle()
        // simulate the user navigating away from edit and into the add flow on the same VM
        viewModel.bind(boardId = "b")

        val form = viewModel.form.value
        assertEquals("", form.nameRu)
        assertEquals("", form.notes)
        assertTrue(form.purchases.isEmpty())
        assertEquals(null, viewModel.editingTeaId.value)
        assertEquals(0, viewModel.placementCount.value)
    }

    @Test
    fun `deleteTea forwards to the repository and notifies on success`() = runTest {
        val tea = Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN)
        coEvery { repository.tea(eq("t1")) } returns tea
        coEvery { repository.placementCountForTea(eq("t1")) } returns 1
        coEvery { repository.deleteTea(eq("t1")) } returns null
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(teaId = "t1")
        advanceUntilIdle()

        var deleted = false
        viewModel.deleteTea { deleted = true }
        advanceUntilIdle()

        assertTrue(deleted)
        coVerify(exactly = 1) { repository.deleteTea(eq("t1")) }
    }

    @Test
    fun `deleteTea is a no-op when not in edit mode`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")

        var deleted = false
        viewModel.deleteTea { deleted = true }
        advanceUntilIdle()

        assertFalse(deleted)
        coVerify(exactly = 0) { repository.deleteTea(any()) }
    }

    @Test
    fun `add-mode draft photos are materialized after the tea is saved`() = runTest {
        coEvery { repository.addTea(eq("b"), any(), any()) } returns AddedTea("tea-new", created = true)
        coEvery { repository.addPhoto(any(), any()) } returns AddPhotoResult.Added("photo-id")

        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameRu = "Да Хун Пао") }

        val uriOne = mockk<Uri>().also { every { it.toString() } returns "content://one" }
        val uriTwo = mockk<Uri>().also { every { it.toString() } returns "content://two" }
        viewModel.onAddPhoto(uriOne)
        viewModel.onAddPhoto(uriTwo)

        // Drafts visible on the strip while we are still composing the form. The `photos`
        // StateFlow is `WhileSubscribed`, so without a subscriber its value stays empty —
        // we assert the underlying draft buffer instead, which is the source of truth for
        // both the strip projection and the materialization-on-save loop.
        assertEquals(2, viewModel.draftPhotos.value.size)

        var saved = false
        viewModel.submit { saved = true }
        advanceUntilIdle()

        assertTrue(saved)
        coVerify(exactly = 1) { repository.addPhoto("tea-new", uriOne) }
        coVerify(exactly = 1) { repository.addPhoto("tea-new", uriTwo) }
        // Drafts cleared so a follow-up bind starts fresh.
        assertTrue(viewModel.draftPhotos.value.isEmpty())
    }

    @Test
    fun `submit surfaces the specific photo failure reason, not a generic message (UX-P1-1)`() = runTest {
        coEvery { repository.addTea(eq("b"), any(), any()) } returns AddedTea("tea-new", created = true)
        coEvery { repository.addPhoto(any(), any()) } returns AddPhotoResult.TooLarge

        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameRu = "Да Хун Пао") }
        viewModel.onAddPhoto(mockk<Uri>().also { every { it.toString() } returns "content://huge" })

        var failure: PhotoSaveFailure? = null
        viewModel.submit { failure = it }
        advanceUntilIdle()

        assertEquals(1, failure?.count)
        assertEquals(R.string.error_photo_too_large, failure?.messageRes)
    }

    @Test
    fun `onAddPhoto in edit mode surfaces the specific out-of-space message (UX-P1-1)`() = runTest {
        val tea = Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN)
        coEvery { repository.tea(eq("t1")) } returns tea
        coEvery { repository.addPhoto(eq("t1"), any()) } returns AddPhotoResult.OutOfSpace

        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(teaId = "t1")
        advanceUntilIdle()

        viewModel.events.test {
            viewModel.onAddPhoto(mockk<Uri>().also { every { it.toString() } returns "content://full-disk" })
            assertEquals(R.string.error_photo_out_of_space, awaitItem().messageRes)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `edit-mode addPhoto delegates to the repository immediately`() = runTest {
        val tea = Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN)
        coEvery { repository.tea(eq("t1")) } returns tea
        coEvery { repository.addPhoto(eq("t1"), any()) } returns AddPhotoResult.Added("photo-id")

        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(teaId = "t1")
        advanceUntilIdle()

        val uri = mockk<Uri>().also { every { it.toString() } returns "content://x" }
        viewModel.onAddPhoto(uri)
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.addPhoto("t1", uri) }
        // Edit mode never stages drafts — the repo flow is the source of truth.
        assertTrue(viewModel.draftPhotos.value.isEmpty())
    }

    @Test
    fun `edit-mode removePhoto and reorderPhotos route through the repository`() = runTest {
        val tea = Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN)
        coEvery { repository.tea(eq("t1")) } returns tea
        coEvery { repository.removePhoto(eq("t1"), any()) } just Runs
        coEvery { repository.reorderPhotos(eq("t1"), any()) } just Runs

        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(teaId = "t1")
        advanceUntilIdle()

        val orderedSlot = slot<List<String>>()
        viewModel.onRemovePhoto("photo-1")
        viewModel.onReorderPhotos(listOf("a", "b", "c"))
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.removePhoto("t1", "photo-1") }
        coVerify(exactly = 1) { repository.reorderPhotos("t1", capture(orderedSlot)) }
        assertEquals(listOf("a", "b", "c"), orderedSlot.captured)
    }

    @Test
    fun `edit-mode photo strip reflects the reactive tea flow, even for a tea with zero placements`() = runTest {
        // The tea is on NO board, so it never appears in repository.boards — the old boards-driven
        // projection could not refresh its strip. The rewire to repository.observeTea must (review
        // 2026-06-19). repository.boards stays the placement-less default from setUp.
        val base = Tea(id = "t1", nameRu = "Чай", type = TeaType.GREEN)
        val teaFlow = MutableStateFlow<Tea?>(base)
        coEvery { repository.tea(eq("t1")) } returns base
        every { repository.observeTea("t1") } returns teaFlow

        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(teaId = "t1")
        advanceUntilIdle()

        viewModel.photos.test {
            assertEquals(emptyList<TeaPhoto>(), awaitItem()) // no photos yet
            // Adding a photo to the tea row re-emits through observeTea -> the strip updates live.
            teaFlow.value = base.copy(photos = listOf(TeaPhoto(id = "ph1", uri = "/fake/p.jpg", position = 0)))
            assertEquals(listOf("ph1"), awaitItem().map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun catalogTea(
        id: Long,
        ru: String? = null,
        en: String? = null,
        pinyin: String? = null,
        type: TeaType = TeaType.GREEN,
        origin: String? = null,
        verification: String = "verified",
    ): CatalogTea = CatalogTea(
        id = id,
        type = type,
        originCountry = origin,
        brand = null,
        verificationStatus = verification,
        names = buildList {
            ru?.let { add(CatalogName("ru", it, isPrimary = true)) }
            en?.let { add(CatalogName("en", it, isPrimary = true)) }
            pinyin?.let { add(CatalogName("pinyin", it, isPrimary = false)) }
        },
    )

    @Test
    fun `catalog search debounces a short-then-valid query into loading then results`() =
        runTest(mainDispatcher) {
            val tea = catalogTea(1, ru = "Лунцзин", pinyin = "lóngjǐng", origin = "Китай")
            coEvery { catalogRepository.search(eq("лунц"), any(), any()) } returns
                CatalogSearchResult.Loaded(listOf(tea), fromCache = false)
            val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

            viewModel.catalogSearch.test {
                assertEquals(CatalogSearchUiState.Idle, awaitItem())
                viewModel.onCatalogQuery("лунц")
                advanceTimeBy(CATALOG_SEARCH_DEBOUNCE_MS + 1)
                // `Loading` may be conflated away by the StateFlow when the (mocked) search
                // resolves synchronously; skip it and assert the settled state.
                var settled = awaitItem()
                if (settled == CatalogSearchUiState.Loading) settled = awaitItem()
                assertTrue(settled is CatalogSearchUiState.Results)
                settled as CatalogSearchUiState.Results
                assertFalse(settled.fromCache)
                assertEquals(listOf("Лунцзин"), settled.teas.map { it.displayName })
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `catalog search ignores queries below the minimum length`() =
        runTest(mainDispatcher) {
            val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

            viewModel.catalogSearch.test {
                assertEquals(CatalogSearchUiState.Idle, awaitItem())
                viewModel.onCatalogQuery("x".repeat(101))
                advanceTimeBy(CATALOG_SEARCH_DEBOUNCE_MS + 1)
                expectNoEvents()
                viewModel.onCatalogQuery("л")
                advanceTimeBy(CATALOG_SEARCH_DEBOUNCE_MS + 1)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
            coVerify(exactly = 0) { catalogRepository.search(any(), any(), any()) }
        }

    @Test
    fun `catalog search runs on a single Han character (UX-P1-4)`() =
        runTest(mainDispatcher) {
            val tea = catalogTea(1, ru = "Пуэр", pinyin = "pǔ'ěr")
            coEvery { catalogRepository.search(eq("茶"), any(), any()) } returns
                CatalogSearchResult.Loaded(listOf(tea), fromCache = false)
            val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

            viewModel.catalogSearch.test {
                assertEquals(CatalogSearchUiState.Idle, awaitItem())
                viewModel.onCatalogQuery("茶")
                advanceTimeBy(CATALOG_SEARCH_DEBOUNCE_MS + 1)
                var settled = awaitItem()
                if (settled == CatalogSearchUiState.Loading) settled = awaitItem()
                assertTrue(settled is CatalogSearchUiState.Results)
                cancelAndIgnoreRemainingEvents()
            }
            coVerify(exactly = 1) { catalogRepository.search(eq("茶"), any(), any()) }
        }

    @Test
    fun `catalog search surfaces empty results when nothing matches`() =
        runTest(mainDispatcher) {
            coEvery { catalogRepository.search(eq("zzzz"), any(), any()) } returns
                CatalogSearchResult.Loaded(emptyList(), fromCache = false)
            val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

            viewModel.catalogSearch.test {
                assertEquals(CatalogSearchUiState.Idle, awaitItem())
                viewModel.onCatalogQuery("zzzz")
                advanceTimeBy(CATALOG_SEARCH_DEBOUNCE_MS + 1)
                var settled = awaitItem()
                if (settled == CatalogSearchUiState.Loading) settled = awaitItem()
                assertEquals(CatalogSearchUiState.Empty, settled)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `catalog search reports offline when the repository falls back with nothing`() =
        runTest(mainDispatcher) {
            coEvery { catalogRepository.search(eq("чай"), any(), any()) } returns CatalogSearchResult.Offline
            val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

            viewModel.catalogSearch.test {
                assertEquals(CatalogSearchUiState.Idle, awaitItem())
                viewModel.onCatalogQuery("чай")
                advanceTimeBy(CATALOG_SEARCH_DEBOUNCE_MS + 1)
                var settled = awaitItem()
                if (settled == CatalogSearchUiState.Loading) settled = awaitItem()
                assertEquals(CatalogSearchUiState.Offline, settled)
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `pickCatalogTea prefills names type and origin and clears the search box`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.onCatalogQuery("лунц")

        viewModel.pickCatalogTea(
            catalogTea(
                1,
                ru = "Лунцзин",
                en = "Dragon Well",
                pinyin = "lóngjǐng",
                type = TeaType.GREEN,
                origin = "Китай",
            ),
        )

        val form = viewModel.form.value
        assertEquals("Лунцзин", form.nameRu)
        assertEquals("Dragon Well", form.nameEn)
        assertEquals("lóngjǐng", form.pinyin)
        assertEquals(TeaType.GREEN, form.type)
        assertEquals("Китай", form.origin)
        assertEquals("", viewModel.catalogQuery.value)
    }

    @Test
    fun `a bare catalog pick leaves the form not dirty (R4-JRN-3)`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")

        // Picking a tea just to look, with zero typing, must not read as unsaved changes — backing out
        // should not warn about data the user never entered.
        viewModel.pickCatalogTea(catalogTea(1, ru = "Лунцзин", type = TeaType.GREEN))

        assertFalse(viewModel.isDirty())
    }

    @Test
    fun `typing before a catalog pick keeps the form dirty so back-out still warns (cross-batch review)`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(vendor = "Acme Tea Co.") } // real unsaved typing the pick doesn't overwrite

        viewModel.pickCatalogTea(catalogTea(2, ru = "Да Хун Пао", type = TeaType.OOLONG))

        // The pick must not fold the typed vendor into the clean baseline — otherwise back-out would
        // silently discard it with no discard-confirmation dialog.
        assertTrue(viewModel.isDirty())
    }

    @Test
    fun `picking a catalog tea keeps a typed name in a locale the catalog lacks`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.update { it.copy(nameEn = "Dragon Well") } // user typed an English name

        // A ru-only catalog entry must not blank the typed nameEn (data loss); its ru name still wins.
        viewModel.pickCatalogTea(catalogTea(1, ru = "Лунцзин", type = TeaType.GREEN))

        assertEquals("Dragon Well", viewModel.form.value.nameEn)
        assertEquals("Лунцзин", viewModel.form.value.nameRu)
    }

    @Test
    fun `pickCatalogTea's Undo does not stomp a different entry the VM was later re-bound to (UX2-P1-8)`() =
        runTest {
            // The VM is reused across navigations (bind() re-fires with a new entryToken for a fresh
            // entry). If the user picks a catalog tea, navigates away before the Undo snackbar times
            // out, and a DIFFERENT Add entry gets bound in the meantime, a still-alive Undo tap must
            // not restore the first entry's stale form over the second entry's fresh one.
            val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
            viewModel.bind(boardId = "b", entryToken = "tok-1")
            viewModel.update { it.copy(nameRu = "Исходное") }

            var onAction: (() -> Unit)? = null
            viewModel.events.test {
                viewModel.pickCatalogTea(catalogTea(1, ru = "Лунцзин", type = TeaType.GREEN))
                onAction = awaitItem().onAction
                cancelAndIgnoreRemainingEvents()
            }

            // A different Add entry is bound before the user taps Undo on the first snackbar.
            viewModel.bind(boardId = "b", entryToken = "tok-2")
            viewModel.update { it.copy(nameRu = "Второй ввод") }

            onAction?.invoke()

            // The stale "tok-1" snapshot (nameRu = "Исходное") must NOT have overwritten tok-2's form.
            assertEquals("Второй ввод", viewModel.form.value.nameRu)
        }

    @Test
    fun `useCatalogDetail prefills the region-preferring origin, not the bare country`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")

        // detail.origin = region ?: originCountry, so the more specific region the sheet showed must
        // win in the form instead of the bare country that toCatalogTea narrows it to.
        viewModel.useCatalogDetail(catalogTeaDetail(9L, ru = "Жоу Гуй", origin = "CN", region = "Уишань, Фуцзянь"))

        assertEquals("Уишань, Фуцзянь", viewModel.form.value.origin)
    }

    @Test
    fun `bind with a catalogTeaId pre-picks the catalog tea into the form`() = runTest {
        // Entered from catalog browse: the form is prefilled from the chosen tea's detail, and the
        // catalog id rides along so submit skips a redundant re-enrichment.
        coEvery { catalogRepository.detail(77L) } returns
            CatalogDetailResult.Loaded(catalogTeaDetail(77L, ru = "Лунцзин", en = "Dragon Well", origin = "CN"))
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.bind(boardId = "b", catalogTeaId = 77L)
        advanceUntilIdle()

        val form = viewModel.form.value
        assertEquals("Лунцзин", form.nameRu)
        assertEquals("Dragon Well", form.nameEn)
        assertEquals("CN", form.origin)
        assertEquals(77L, form.catalogTeaId)
    }

    @Test
    fun `bind with a catalogTeaId leaves the form empty when the detail fetch fails`() = runTest {
        coEvery { catalogRepository.detail(77L) } returns CatalogDetailResult.Offline
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.bind(boardId = "b", catalogTeaId = 77L)
        advanceUntilIdle()

        assertEquals("", viewModel.form.value.nameRu)
        assertEquals(null, viewModel.form.value.catalogTeaId)
    }

    @Test
    fun `addManuallyFromQuery carries the trimmed query into the name and arms focus`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.onCatalogQuery("  Дянь Хун  ")

        viewModel.addManuallyFromQuery()

        assertEquals("Дянь Хун", viewModel.form.value.nameRu)
        assertEquals("", viewModel.catalogQuery.value)
        assertTrue(viewModel.consumeNameRequiredFocus())
    }

    @Test
    fun `openCatalogDetail loads and surfaces the detail`() = runTest(mainDispatcher) {
        val detail = catalogTeaDetail(1, ru = "Лунцзин")
        coEvery { catalogRepository.detail(1) } returns CatalogDetailResult.Loaded(detail)
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.catalogDetail.test {
            assertEquals(CatalogDetailUiState.Hidden, awaitItem())
            viewModel.openCatalogDetail(1)
            // `Loading` may be conflated away when the (mocked) fetch resolves synchronously.
            var settled = awaitItem()
            if (settled == CatalogDetailUiState.Loading) settled = awaitItem()
            assertTrue(settled is CatalogDetailUiState.Loaded)
            assertEquals("Лунцзин", (settled as CatalogDetailUiState.Loaded).detail.nameRu)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `useCatalogDetail prefills the form and clears the search`() = runTest(mainDispatcher) {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.onCatalogQuery("лунц")

        viewModel.useCatalogDetail(
            catalogTeaDetail(1, ru = "Лунцзин", en = "Dragon Well", pinyin = "lóngjǐng", origin = "CN"),
        )

        val form = viewModel.form.value
        assertEquals("Лунцзин", form.nameRu)
        assertEquals("Dragon Well", form.nameEn)
        assertEquals(TeaType.GREEN, form.type)
        assertEquals("CN", form.origin)
        assertEquals("", viewModel.catalogQuery.value)
    }

    @Test
    fun `closeCatalogDetail hides the sheet after it was opened`() = runTest(mainDispatcher) {
        val detail = catalogTeaDetail(1, ru = "Лунцзин")
        coEvery { catalogRepository.detail(1) } returns CatalogDetailResult.Loaded(detail)
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.catalogDetail.test {
            assertEquals(CatalogDetailUiState.Hidden, awaitItem())
            viewModel.openCatalogDetail(1)
            var settled = awaitItem()
            if (settled == CatalogDetailUiState.Loading) settled = awaitItem()
            assertTrue(settled is CatalogDetailUiState.Loaded)
            viewModel.closeCatalogDetail()
            assertEquals(CatalogDetailUiState.Hidden, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `retryCatalogDetail re-fetches after an error`() = runTest(mainDispatcher) {
        val detail = catalogTeaDetail(1, ru = "Лунцзин")
        coEvery { catalogRepository.detail(1) } returnsMany
            listOf(CatalogDetailResult.Error, CatalogDetailResult.Loaded(detail))
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.catalogDetail.test {
            assertEquals(CatalogDetailUiState.Hidden, awaitItem())
            viewModel.openCatalogDetail(1)
            var first = awaitItem()
            if (first == CatalogDetailUiState.Loading) first = awaitItem()
            assertEquals(CatalogDetailUiState.Error, first)
            viewModel.retryCatalogDetail()
            var second = awaitItem()
            if (second == CatalogDetailUiState.Loading) second = awaitItem()
            assertTrue(second is CatalogDetailUiState.Loaded)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun catalogTeaDetail(
        id: Long,
        ru: String? = null,
        en: String? = null,
        pinyin: String? = null,
        type: TeaType = TeaType.GREEN,
        origin: String? = null,
        region: String? = null,
        verification: String = "verified",
    ): CatalogTeaDetail = CatalogTeaDetail(
        id = id,
        type = type,
        originCountry = origin,
        region = region,
        cultivar = null,
        oxidationMin = null,
        oxidationMax = null,
        brand = null,
        image = null,
        names = buildList {
            ru?.let { add(CatalogName("ru", it, isPrimary = true)) }
            en?.let { add(CatalogName("en", it, isPrimary = true)) }
            pinyin?.let { add(CatalogName("pinyin", it, isPrimary = false)) }
        },
        descriptions = emptyList(),
        flavors = emptyList(),
        provenance = CatalogProvenance(
            source = "curated",
            sourceUrl = null,
            license = null,
            verificationStatus = verification,
            confidence = null,
        ),
    )

    @Test
    fun `label candidates use the offline catalog and never send unreviewed text`() = runTest {
        val options = listOf(catalogTea(1, ru = "Лунцзин"), catalogTea(2, ru = "Грузинский чай"))
        val label = "Зелёный чай Лунц3ин 2025"
        val names = com.macsia.teatiers.data.repository.labelSuggestions(label, label, options)
        assertEquals(listOf("Лунцзин"), names)
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized(label, label)
        coEvery { catalogRepository.suggestNames(label, label) } returns names
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabel(mockk())
        advanceUntilIdle()
        assertEquals(names, (vm.scan.value as ScanUiState.Review).suggestions)
        coVerify(exactly = 0) { catalogRepository.search(any(), any(), any()) }
    }

    @Test
    fun `search uses only reviewed text and preserves the draft`() = runTest {
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized("Лунц3ин", "Лунц3ин")
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.update { it.copy(nameRu = "Мой чай", sourceText = "Описание", notes = "Заметка") }
        val before = vm.form.value
        vm.scanLabel(mockk())
        advanceUntilIdle()
        assertEquals("", vm.catalogQuery.value)
        assertTrue(vm.searchScannedName("  Лунцзин  "))
        assertEquals("Лунцзин", vm.catalogQuery.value)
        assertEquals(before, vm.form.value)
        assertEquals(ScanUiState.Idle, vm.scan.value)
        assertFalse(vm.searchScannedName("Assam"))
        assertEquals("Лунцзин", vm.catalogQuery.value)
    }

    @Test
    fun `invalid scans keep review open and a single Han character is searchable`() = runTest {
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized("茶", "茶")
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabel(mockk())
        advanceUntilIdle()
        for (invalid in listOf(" ", "a", "x".repeat(101))) {
            assertFalse(vm.searchScannedName(invalid))
            assertTrue(vm.scan.value is ScanUiState.Review)
            assertEquals("", vm.catalogQuery.value)
        }
        assertTrue(isSearchableQuery("x".repeat(100)))
        assertTrue(vm.searchScannedName("茶"))
        assertEquals("茶", vm.catalogQuery.value)
    }

    @Test
    fun `review sends the edited sample to the normal save path once`() = runTest {
        val text = "Garden • Жасмин\n50 г · 25 пакетиков · 80–85 °C · 4–5 минут · 1 г на 100 мл\nЗелёный чай"
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized("raw", text)
        coEvery { repository.addTea(any(), any(), any()) } returns AddedTea("tea-1", created = true)
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.bind(boardId = "b")
        vm.update { it.copy(notes = "Моя заметка", tierId = "s", sourceText = "Описание") }
        val initial = vm.form.value
        vm.scanLabel(mockk())
        advanceUntilIdle()
        val preview = (vm.scan.value as ScanUiState.Review).card(initial)
        assertEquals(ScannedCard("Жасмин", "Garden", TeaType.GREEN, "50 г", "25 пакетиков", "80–85 °C", "4–5 минут", "1 г на 100 мл"), preview)
        assertFalse(vm.applyScannedCard(preview.copy(name = " ")))
        assertEquals(initial, vm.form.value)
        val corrected = preview.copy(name = "Белый жасмин", type = TeaType.WHITE, weight = "60 г", bags = "")
        repeat(2) { if (vm.applyScannedCard(corrected)) vm.submit {} }
        advanceUntilIdle()
        coVerify(exactly = 1) {
            repository.addTea(eq("b"), match {
                it.nameRu == "Белый жасмин" && it.type == TeaType.WHITE && it.vendor == "Garden" &&
                    it.notes == "Моя заметка\n60 г · 80–85 °C · 4–5 минут · 1 г на 100 мл"
            }, eq("s"))
        }
        assertEquals("Описание", vm.form.value.sourceText)
        assertEquals(ScanUiState.Idle, vm.scan.value)
    }

    @Test
    fun `a Chinese scan uses the Chinese name field and is safe to cancel`() = runTest {
        val text = "春 • 金芽红茶\n100克\nTea"
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized("Tea", text)
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.bind(boardId = "b")
        vm.scanLabel(mockk())
        advanceUntilIdle()
        val preview = (vm.scan.value as ScanUiState.Review).card(vm.form.value)
        val result = preview.applyTo(vm.form.value)
        assertEquals("金芽红茶", result.nameZh)
        assertEquals("Красный чай «Золотые почки»", result.nameRu)
        assertEquals("jīn yá hóng chá", result.pinyin)
        assertEquals("100克", result.notes)
        assertEquals(TeaType.BLACK, result.type)
        vm.cancelScan()
        assertFalse(vm.applyScannedCard(preview))
        assertEquals(AddTeaForm(), vm.form.value)
    }

    @Test
    fun `bag counts tolerate OCR letter errors but not conflicting amounts or advertising`() {
        fun bags(text: String) = ScanUiState.Review(text).card(AddTeaForm()).bags
        assertEquals("25 пакетиков", bags("25 накетнков с конвертом"))
        assertEquals("20 пакетиков", bags("Garden • Жасмин\n20 пакетиков\n20 пакетиков чая"))
        assertEquals("", bags("20 пакетиков или 50 пакетиков"))
        assertEquals("", bags("40 чашек 30 г"))
    }

    @Test
    fun `plain OCR preserves existing draft fields and never auto saves marketing text`() {
        val raw = ScanUiState.Review("25 пакетиков 10 г скидка 99%")
        assertEquals("", raw.card(AddTeaForm()).name)
        val form = AddTeaForm(nameEn = "Earl Grey", vendor = "Shop", notes = "Original", catalogTeaId = 12L)
        val draft = raw.card(form)
        assertEquals(form.copy(notes = "Original\n25 пакетиков"), draft.applyTo(form))
        assertEquals(null, draft.copy(name = "Other").applyTo(form).catalogTeaId)
        assertEquals("Улун", ScanUiState.Review("Улун").card(AddTeaForm()).name)
    }

    @Test
    fun `scanLabel surfaces the corrected text for review`() = runTest {
        // Review prefills the CORRECTED text, not the raw OCR (decision #125).
        coEvery { catalogRepository.ocr(any(), any()) } returns
            OcrResult.Recognized(text = "Зелёныи чаи, Сиху", corrected = "Зелёный чай, Сиху")
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.scanLabel(mockk())
        advanceUntilIdle()

        val state = viewModel.scan.value
        assertTrue(state is ScanUiState.Review)
        assertEquals("Зелёный чай, Сиху", (state as ScanUiState.Review).text)
        // Not applied yet — the review must be confirmed first (the opt-in/preview guardrail).
        assertEquals("", viewModel.form.value.sourceText)
    }

    @Test
    fun `re-binding to a different entry cancels an in-flight scan (UX3-P1-5)`() = runTest {
        // Gate the OCR call so the scan is genuinely still Recognizing (in-flight) at re-bind time —
        // this directly proves bind() kills the live coroutine, not just an already-settled review.
        val gate = CompletableDeferred<Unit>()
        coEvery { catalogRepository.ocr(any(), any()) } coAnswers { gate.await(); OcrResult.Recognized("текст", "текст") }
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b", entryToken = "e1")
        viewModel.scanLabel(mockk())
        advanceUntilIdle()
        assertEquals(ScanUiState.Recognizing, viewModel.scan.value)

        // A genuinely new Add/Edit session (fresh token) must abort the in-flight scan so its Review
        // can't pop onto the new form and merge tea A's packaging text into tea B.
        viewModel.bind(boardId = "b", entryToken = "e2")
        assertEquals(ScanUiState.Idle, viewModel.scan.value)

        // Even when the cancelled OCR call's gate later completes, no stale Review may resurrect.
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(ScanUiState.Idle, viewModel.scan.value)
    }

    @Test
    fun `cancelScan aborts an in-flight recognition and no stale review resurrects (UX3-P1-6)`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { catalogRepository.ocr(any(), any()) } coAnswers { gate.await(); OcrResult.Recognized("x", "x") }
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.bind(boardId = "b")
        viewModel.scanLabel(mockk())
        advanceUntilIdle() // runs up to the gated OCR call
        assertEquals(ScanUiState.Recognizing, viewModel.scan.value)

        viewModel.cancelScan()
        advanceUntilIdle()
        assertEquals(ScanUiState.Idle, viewModel.scan.value)

        // Even if the now-cancelled OCR call's gate later completes, no stale Review may pop up.
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(ScanUiState.Idle, viewModel.scan.value)
    }

    @Test
    fun `applyScannedText fills sourceText and closes the review`() = runTest {
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized("Зелёный чай", "Зелёный чай")
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.scanLabel(mockk())
        advanceUntilIdle()

        viewModel.applyScannedText("Зелёный чай")

        assertEquals("Зелёный чай", viewModel.form.value.sourceText)
        assertEquals(ScanUiState.Idle, viewModel.scan.value)
    }

    @Test
    fun `applyScannedText appends to existing sourceText`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        viewModel.update { it.copy(sourceText = "С упаковки") }

        viewModel.applyScannedText("  Распознанный текст  ")

        assertEquals("С упаковки\nРаспознанный текст", viewModel.form.value.sourceText)
    }

    @Test
    fun `applyScannedText truncates over the cap and emits the truncated snackbar exactly once`() = runTest {
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        val events = mutableListOf<ShowSnackbar>()
        backgroundScope.launch { viewModel.events.collect { events += it } }

        viewModel.applyScannedText("a".repeat(SourceTextMaxLength + 500))
        advanceUntilIdle()

        assertEquals(SourceTextMaxLength, viewModel.form.value.sourceText.length)
        assertEquals(1, events.size)
    }

    @Test
    fun `a blank recognition stays idle and does not touch sourceText`() = runTest {
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized("   ", "   ")
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.scanLabel(mockk())
        advanceUntilIdle()

        assertEquals(ScanUiState.Idle, viewModel.scan.value)
        assertEquals("", viewModel.form.value.sourceText)
    }

    @Test
    fun `an offline scan clears the spinner without a review`() = runTest {
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Offline
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.scanLabel(mockk())
        advanceUntilIdle()

        assertEquals(ScanUiState.Idle, viewModel.scan.value)
    }

    @Test
    fun `an unreadable image clears the spinner and never calls the sidecar`() = runTest {
        coEvery { imageReader.read(any()) } returns null
        val viewModel = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)

        viewModel.scanLabel(mockk())
        advanceUntilIdle()

        assertEquals(ScanUiState.Idle, viewModel.scan.value)
        coVerify(exactly = 0) { catalogRepository.ocr(any(), any()) }
    }

    @Test
    fun previewAcceptsEditsBeforeVisionAndPreservesBothTitles() = runTest {
        val gate = CompletableDeferred<Unit>()
        val raw = "凤牌红茶 滇红工夫红茶 净含量：60克"
        coEvery { catalogRepository.ocr(any(), true) } returns
            OcrResult.Recognized(raw, "凤牌 • 滇红工夫红茶\n$raw", true)
        coEvery { catalogRepository.ocr(any(), false) } coAnswers {
            gate.await()
            OcrResult.Recognized(raw, "凤牌 • 金针\n60克\n$raw")
        }
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabel(mockk())
        advanceUntilIdle()
        val preview = vm.scan.value as ScanUiState.Review
        val card = preview.card(vm.form.value)
        assertEquals("滇红工夫红茶", card.name)
        vm.keepScanDraft(card.copy(nameRu = "Мой чай", vendor = "", pinyin = "my edit"), "Заметка")
        gate.complete(Unit)
        advanceUntilIdle()
        val final = vm.scan.value as ScanUiState.Review
        val updated = final.card(vm.form.value)
        assertEquals("金针", updated.name)
        assertEquals("Мой чай", updated.nameRu)
        assertEquals("my edit", updated.pinyin)
        assertEquals("", updated.vendor)
        assertEquals("Заметка", final.text)
        assertTrue(vm.applyScannedCard(updated))
        assertEquals("滇红工夫红茶", vm.form.value.product)
        assertEquals("金针", vm.form.value.nameZh)
    }

    @Test
    fun rateLimitedRefinementLeavesTheEditablePreview() = runTest {
        coEvery { catalogRepository.ocr(any(), true) } returns OcrResult.Recognized("茶", "Молочный улун", true)
        coEvery { catalogRepository.ocr(any(), false) } returns OcrResult.RateLimited
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabel(mockk())
        advanceUntilIdle()
        val card = (vm.scan.value as ScanUiState.Review).card(vm.form.value)
        assertEquals("Молочный улун", card.name)
        assertTrue(vm.batch.value.active == null)
        assertTrue(vm.applyScannedCard(card.copy(name = "Мой улун")))
        assertEquals("Мой улун", vm.form.value.nameRu)
        coVerify(exactly = 1) { catalogRepository.ocr(any(), false) }
    }

    @Test
    fun saveWhileRefiningCannotReopenReview() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { catalogRepository.ocr(any(), true) } returns OcrResult.Recognized("茶", "Молочный улун", true)
        coEvery { catalogRepository.ocr(any(), false) } coAnswers {
            gate.await()
            OcrResult.Recognized("茶", "Чужой чай")
        }
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabel(mockk())
        advanceUntilIdle()
        val card = (vm.scan.value as ScanUiState.Review).card(vm.form.value)
        assertTrue(vm.applyScannedCard(card))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(ScanUiState.Idle, vm.scan.value)
        assertEquals("Молочный улун", vm.form.value.nameRu)
    }

    @Test
    fun recoveredUnitNeedsOwnerConfirmation() {
        val raw = "凤庆红茶 净含量：80克?"
        val card = ScanUiState.Review("凤庆红茶\n80克\n$raw", raw = raw).card(AddTeaForm())
        assertEquals("80克", card.weight)
        assertTrue(card.checkWeight)
        assertFalse(card.ready)
        assertTrue(card.copy(checkWeight = false).ready)
    }

    @Test
    fun separateOriginClaimsFromBrandAndGeographicHints() {
        assertEquals("Юньнань · 雲南省", printedOrigin("產區：雲南省"))
        assertEquals("Фуцзянь", printedOrigin("Регион производства: Фуцзянь"))
        assertEquals("Юньнань", printedOrigin("Grown in Yunnan"))
        assertEquals("", printedOrigin("产地：云南省 产地：福建省"))
        assertEquals("", printedOrigin("云南滇红集团 凤庆红茶 正宗凤庆滇红茶"))
        assertEquals("Фэнцин · 凤庆", originHint("正宗凤庆滇红茶"))
        assertEquals("", originHint("凤庆红茶 云南滇红集团"))
    }

    @Test
    fun retryOnlyFailedPhotoAndKeepManualCorrection() = runTest {
        val uris = List(2) { mockk<Uri>() }
        coEvery { catalogRepository.ocr(any(), any()) } returnsMany listOf(
            OcrResult.Recognized("滇紅茶", "滇紅茶"), OcrResult.UnreadableImage,
            OcrResult.Recognized("净含量：150克", "滇红茶\n150克\n茶"),
        )
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabels(uris)
        advanceUntilIdle()
        assertEquals(setOf(1), vm.batch.value.failed)
        val card = (vm.scan.value as ScanUiState.Review).card(vm.form.value)
        vm.keepScanDraft(card.copy(nameRu = "Мой чай", keepPhotos = true), "Описание")
        vm.retryScan(1)
        advanceUntilIdle()
        coVerify(exactly = 1) { imageReader.read(uris[0]) }
        coVerify(exactly = 2) { imageReader.read(uris[1]) }
        val saved = (vm.scan.value as ScanUiState.Review).card(vm.form.value)
        assertEquals("Мой чай", saved.nameRu)
        assertEquals("150克", saved.weight)
        assertTrue(vm.applyScannedCard(saved))
        assertEquals(uris, vm.draftPhotos.value.map { it.uri })
    }

    @Test
    fun recoverOnlyCorroboratedMixedScriptHeading() {
        val category = "КИТАЙСКИЙ ЧАЙ УЛУН"
        val noisy = "МОЛОЧНЫЙ YnYH ОТБОРНЫЙ ЛИСТОВОЙ 100r"
        val card = ScanUiState.Review("$category $noisy").card(AddTeaForm())
        assertEquals("Молочный улун", card.name)
        assertTrue(card.checkWeight)
        assertFalse(card.ready)
        assertEquals("", ScanUiState.Review(noisy).card(AddTeaForm()).name)
        assertEquals("", ScanUiState.Review("ЧАЙ ПУЭР $noisy").card(AddTeaForm()).name)
        assertEquals("Мой чай", ScanUiState.Review("$category $noisy").card(AddTeaForm(nameRu = "Мой чай")).name)
    }

    @Test
    fun singleLineTitlesRequireAnIndependentDecision() {
        val form = AddTeaForm()
        val preview = ScanUiState.Review("Красный чай").append(ScanUiState.Review("Белый чай"), form).card(form)
        assertFalse(preview.ready)
        val chooseName = preview.choose(ScanField.NAME, preview.conflicts.getValue(ScanField.NAME).last())
        assertFalse(chooseName.ready)
        assertEquals("Белый чай", chooseName.name)
        assertTrue(chooseName.choose(ScanField.TYPE, Reading("WHITE", 2)).ready)
    }

    @Test
    fun mergePartialScanAndConfirmConflictingWeight() = runTest {
        coEvery { catalogRepository.ocr(any(), any()) } returnsMany listOf(
            OcrResult.Recognized("鐵觀音 净含量：50克", "鐵觀音\n50克\n茶"),
            OcrResult.UnreadableImage,
            OcrResult.Recognized("产地：福建省", "铁观音\n60 г · 5秒\n茶"),
        )
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabels(List(3) { mockk<Uri>() })
        advanceUntilIdle()
        val review = vm.scan.value as ScanUiState.Review
        assertEquals(2, review.count)
        assertEquals(1, review.failed)
        assertTrue(review.text.contains("60 г"))
        val card = review.card(vm.form.value)
        assertEquals("鐵觀音", card.name)
        assertEquals(TeaType.OOLONG, card.type)
        assertEquals("Фуцзянь · 福建省", card.origin)
        assertEquals("50克", card.weight)
        assertEquals("5秒", card.time)
        assertEquals(listOf(Reading("50克", 1), Reading("60 г", 3)), card.conflicts[ScanField.WEIGHT])
        assertFalse(vm.applyScannedCard(card))
        assertTrue(vm.applyScannedCard(card.choose(ScanField.WEIGHT, Reading("50克", 1))))
        assertEquals("50克 · 5秒", vm.form.value.notes)
    }

    @Test
    fun cancelExtraPhotoAndKeepEdits() = runTest {
        val gate = CompletableDeferred<Unit>()
        val front = OcrResult.Recognized("чай", "Garden • Жасмин\n50 г\nчай")
        coEvery { catalogRepository.ocr(any(), any()) } returns front
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabel(mockk())
        advanceUntilIdle()
        val edited = (vm.scan.value as ScanUiState.Review).card(vm.form.value).copy(name = "Мой чай", weight = "")
        vm.keepScanDraft(edited, "Мой текст")
        val saved = vm.scan.value
        coEvery { catalogRepository.ocr(any(), any()) } coAnswers { gate.await(); front }
        vm.scanLabel(mockk())
        advanceUntilIdle()
        vm.stopRecognition()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(saved, vm.scan.value)
        vm.scanLabel(mockk())
        advanceUntilIdle()
        val review = vm.scan.value as ScanUiState.Review
        assertTrue(review.text.startsWith("Мой текст"))
        assertEquals("", review.card(vm.form.value).weight)
        assertEquals("Мой чай", review.card(vm.form.value).name)
    }

    @Test
    fun uncertainGramsNeedConfirmation() = runTest {
        for (unit in listOf("r", "F", " rp")) {
            val text = "Чай улун 100$unit"
            val card = ScanUiState.Review("Улун\n100 г\n$text", raw = text).card(AddTeaForm())
            assertFalse(card.ready)
            assertTrue(card.copy(weight = "").ready)
            assertTrue(card.copy(checkWeight = false).ready)
        }
        for (raw in listOf("Чай цена 100r", "Чай 100F на 150 мл", "100r", "Чай 100°F", "Чай 10r 20r")) {
            assertEquals("", ScanUiState.Review("Улун", raw = raw).card(AddTeaForm()).weight)
        }
        val text = "Чай улун 100r"
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized(text, "Улун\n$text")
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabel(mockk())
        advanceUntilIdle()
        val card = (vm.scan.value as ScanUiState.Review).card(vm.form.value)
        assertEquals("100 г", card.weight)
        assertFalse(vm.applyScannedCard(card))
        assertTrue(vm.applyScannedCard(card.copy(checkWeight = false)))
    }

    @Test
    fun checkLimitBeforeDecodingAndDeduplicateUris() = runTest {
        val vm = AddTeaViewModel(repository, catalogRepository, enrichmentManager, imageReader)
        vm.scanLabels(List(MaxScanPhotos + 1) { mockk<Uri>() })
        advanceUntilIdle()
        assertEquals(ScanUiState.Idle, vm.scan.value)
        val same = mockk<Uri>()
        coEvery { catalogRepository.ocr(any(), any()) } returns OcrResult.Recognized("чай", "Жасмин")
        vm.scanLabels(listOf(same, same))
        advanceUntilIdle()
        assertEquals(1, (vm.scan.value as ScanUiState.Review).count)
        coVerify(exactly = 1) { catalogRepository.ocr(any(), any()) }
    }

    @Test
    fun brewingFromBackDoesNotSilentlyChangeTeaType() {
        val form = AddTeaForm()
        val back = ScanUiState.Review("名：红茶包 重量（称重重量50g） 保质期：540天 用85-95C左右开水泡5秒即可饮用")
        val card = ScanUiState.Review("鐵觀音").append(back, form).card(form)
        assertEquals("鐵觀音", card.name)
        assertEquals("50g", card.weight)
        assertEquals("85–95 °C", card.temperature)
        assertEquals("5 сек", card.time)
        assertEquals(TeaType.OOLONG, card.type)
        assertEquals("BLACK", card.conflicts.getValue(ScanField.TYPE).last().value)
        assertFalse(card.ready)
        assertTrue(card.choose(ScanField.TYPE, Reading("OOLONG", 1)).ready)
        for (invalid in listOf("存放温度85°C 540天", "用95~85°C泡5秒", "用85°C泡10", "用85°C泡0秒")) {
            assertEquals("", ScanUiState.Review(invalid).card(form).time)
        }
    }
}
