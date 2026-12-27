package com.macsia.teatiers.data.repository

import android.net.Uri
import android.util.Log
import com.macsia.teatiers.data.db.BoardEntity
import com.macsia.teatiers.data.db.BoardWithChildren
import com.macsia.teatiers.data.db.FlavorEntity
import com.macsia.teatiers.data.db.PhotoEntity
import com.macsia.teatiers.data.db.PhotoPosition
import com.macsia.teatiers.data.db.PlacementEntity
import com.macsia.teatiers.data.db.PlacementMove
import com.macsia.teatiers.data.db.PurchaseLocationEntity
import com.macsia.teatiers.data.db.TastingEntity
import com.macsia.teatiers.data.db.entity
import com.macsia.teatiers.domain.model.Inventory
import com.macsia.teatiers.domain.model.StockUse
import com.macsia.teatiers.domain.model.Tasting
import com.macsia.teatiers.data.db.TeaDao
import com.macsia.teatiers.data.db.TeaMatchKeyRow
import com.macsia.teatiers.data.db.TeaMergeFields
import com.macsia.teatiers.data.db.TeaSampleEntity
import com.macsia.teatiers.data.db.TierEntity
import com.macsia.teatiers.data.db.TierPosition
import com.macsia.teatiers.data.db.toDomain
import com.macsia.teatiers.data.db.toEntities
import com.macsia.teatiers.data.db.toFlavorEntities
import com.macsia.teatiers.data.db.toSeedEntities
import com.macsia.teatiers.data.photos.PhotoCopyResult
import com.macsia.teatiers.data.photos.PhotoStore
import com.macsia.teatiers.data.sample.SampleBoardProvider
import com.macsia.teatiers.di.AppScope
import com.macsia.teatiers.domain.model.Board
import com.macsia.teatiers.domain.model.FlavorScore
import com.macsia.teatiers.domain.model.PhotoSource
import com.macsia.teatiers.domain.model.Placement
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaPhoto
import com.macsia.teatiers.domain.model.TierTemplate
import com.macsia.teatiers.domain.model.seedTiers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** How many consecutive failed `boards` reads re-subscribe before falling back to an empty list (UX3-P2-6). */
private const val BOARDS_READ_MAX_RETRIES = 3
private const val BOARDS_READ_RETRY_DELAY_MS = 500L

/** Result of [TeaBoardRepository.addTea]: the resolved user-tea id and whether a new row was inserted. */
data class AddedTea(val teaId: String, val created: Boolean)

/** Outcome of [TeaBoardRepository.addPhoto] (UX-P1-1): carries WHY a photo wasn't added, not just that. */
sealed class AddPhotoResult {
    data class Added(val photoId: String) : AddPhotoResult()
    data object TooLarge : AddPhotoResult()
    data object OutOfSpace : AddPhotoResult()

    /** The tea is unknown, or the copy failed for another reason (permission, I/O). */
    data object Failed : AddPhotoResult()
}

/**
 * A board removed by [TeaBoardRepository.deleteBoard], captured with the rows that cascaded with
 * it so [TeaBoardRepository.restoreBoard] can fully reinstate it (backs the delete Undo).
 */
data class DeletedBoard(
    val board: BoardEntity,
    val tiers: List<TierEntity>,
    val placements: List<PlacementEntity>,
)

/**
 * A tier removed by [TeaBoardRepository.removeTier], captured with the placements it held (each
 * with its in-tier slot) so [TeaBoardRepository.restoreTier] can put them back (Undo).
 */
data class DeletedTier(
    val tier: TierEntity,
    val placements: List<PlacementEntity>,
)

/**
 * A user-tea removed by [TeaBoardRepository.deleteTea], captured with everything that cascaded
 * with it — its flavors, purchases, placements on every board, and photo rows — so
 * [TeaBoardRepository.restoreTea] can fully reinstate it (backs the delete Undo). The photo
 * *files* are not part of the snapshot: they are left on disk for the restore to re-reference.
 */
data class DeletedTea(
    val tea: TeaSampleEntity,
    val flavors: List<FlavorEntity>,
    val purchases: List<PurchaseLocationEntity>,
    val placements: List<PlacementEntity>,
    val photos: List<PhotoEntity>,
    val tastings: List<TastingEntity> = emptyList(),
)

/**
 * Room-backed single source of truth for boards (M1; shared-teas reopening per decisions.md
 * #42). Boards are exposed as a hot [StateFlow] collected on the app scope so the synchronous
 * reads below see loaded data and an added tea shows up on every screen at once.
 *
 * R4-PWR-2 (REVIEWED, accepted): because the `boards` flow materialises the full nested board
 * tree, any write to a related table re-runs that assembly on [Dispatchers.Default] even when no
 * board screen is visible. This is a deliberate trade-off, not an oversight (decisions #34/#39): the
 * hot, app-scoped flow is what lets the dozens of synchronous `boards.value` validation readers work,
 * and it never touches the main thread. Switching to `WhileSubscribed` would stale those readers and
 * break the [_boardsLoaded] retry invariant, so the recompute cost is knowingly accepted here.
 *
 * After the shared-teas reopening teas are user-global: each board exposes [Placement]s, the
 * underlying [Tea] is shared across boards, and edits to a tea ripple to every board it sits
 * on. A new tea reuses an existing user-tea ONLY by catalog identity (decision #132 / v7 finding
 * #17); a custom (non-catalog) add always creates a new sample — a name match is a non-blocking
 * suggestion, never a silent auto-merge.
 *
 * On first run (empty DB) the store is seeded from [SampleBoardProvider]; later runs read what
 * the user saved. v1 → v2 schema migration is destructive (the builder configures
 * `fallbackToDestructiveMigration` — acceptable pre-launch).
 */
@Singleton
class TeaBoardRepository @Inject constructor(
    private val dao: TeaDao,
    private val photoStore: PhotoStore,
    @AppScope private val scope: CoroutineScope,
    seed: SampleBoardProvider,
    onboarding: OnboardingState,
) {

    /**
     * Wall-clock used when stamping new photo rows. Tests override it with a fixed value via
     * [setClockForTest] (Hilt can't resolve a function-type binding, so this stays a plain
     * field rather than a constructor parameter).
     */
    private var clock: () -> Long = System::currentTimeMillis

    internal fun setClockForTest(clock: () -> Long) {
        this.clock = clock
    }

    // Serializes the resolve-or-create critical section in [addTea]. The dedup (name/catalog match →
    // placementExists → insert) spans several suspend DAO calls that can't share one @Transaction (the
    // Unicode-aware name match runs in Kotlin, not SQLite), so two concurrent adds could both resolve
    // "no match" and insert duplicate teas. ponytail: one global lock — adds are user-driven and rare, so
    // there is no throughput cost; a per-board lock is the upgrade path only if that ever changes.
    private val addTeaLock = Mutex()

    private val _boardsLoaded = MutableStateFlow(false)

    /**
     * Flips true on the first DB emission of [boards] so the home screen can show a spinner instead of
     * flashing the "no boards yet" empty state before Room's first read lands on a cold start. The
     * seeded `emptyList()` of [boards] is indistinguishable from a genuinely empty corpus by value
     * alone, so loaded-ness needs its own signal.
     */
    val boardsLoaded: StateFlow<Boolean> = _boardsLoaded.asStateFlow()

    // Consecutive `boards` read failures. Reset on every healthy emission (the onEach below) so the
    // retry budget counts a single failure *burst*, not lifetime failures — `boards` is Eagerly-collected
    // once for the whole process, so retryWhen's built-in `attempt` would otherwise accumulate unrelated
    // hiccups across the app's life and freeze the flow on the Nth ever. Single collector → plain var.
    private var boardsReadFailures = 0

    val boards: StateFlow<List<Board>> = dao.observeBoards()
        .map { rows -> rows.map(BoardWithChildren::toDomain) }
        // A raw Room read error would otherwise propagate to this app-scope collector and, with no
        // CoroutineExceptionHandler, reach the thread's default handler → app crash; and the StateFlow
        // would stop updating, freezing every board screen.
        // UX3-P2-6: a transient error used to hit the terminal catch below and freeze the flow at
        // emptyList() for the whole process (a user with 10 boards would then see the empty home state
        // — reads as data loss). Re-subscribe a few times with a short backoff first so a transient
        // failure self-heals; only a sustained burst falls through to the empty-list fallback.
        .onEach { boardsReadFailures = 0 } // a healthy emission re-arms the retry budget
        .retryWhen { cause, _ ->
            if (boardsReadFailures++ < BOARDS_READ_MAX_RETRIES) {
                Log.w("TeaBoardRepository", "boards read failed (${boardsReadFailures} in a row), retrying", cause)
                delay(BOARDS_READ_RETRY_DELAY_MS)
                true
            } else {
                false
            }
        }
        .catch { e ->
            Log.e("TeaBoardRepository", "boards read failed permanently", e)
            emit(emptyList())
        }
        .onEach { _boardsLoaded.value = true }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * The user's whole tea collection across boards (decisions.md #27), as a cold Room flow —
     * the "my teas" screen collects it while open. Unlike [boards] this has no synchronous
     * reader, so it is not eagerly shared.
     */
    // Consecutive allTeas read failures, reset on a healthy emission — same rationale as
    // [boardsReadFailures]: the built-in retryWhen `attempt` never resets after a recovered failure, so
    // within one continuous collection three separate recovered hiccups would still exhaust the budget
    // and freeze the list at empty. Only My Teas collects this, one collector at a time, so a plain var
    // is safe (a fresh collection also resets it via the onEach below).
    private var allTeasReadFailures = 0

    val allTeas: Flow<List<Tea>> = dao.observeAllTeas()
        .map { rows -> rows.map { it.toDomain() } }
        // A transient Room error here would otherwise reach the My Teas collector with no
        // CoroutineExceptionHandler (→ crash) and strand its loading spinner (final review); harden it
        // exactly like [boards].
        .onEach { allTeasReadFailures = 0 }
        .retryWhen { cause, _ ->
            if (allTeasReadFailures++ < BOARDS_READ_MAX_RETRIES) {
                Log.w("TeaBoardRepository", "allTeas read failed ($allTeasReadFailures in a row), retrying", cause)
                delay(BOARDS_READ_RETRY_DELAY_MS)
                true
            } else {
                false
            }
        }
        .catch { e ->
            Log.e("TeaBoardRepository", "allTeas read failed permanently", e)
            emit(emptyList())
        }

    init {
        scope.launch {
            // Seed sample boards only on the TRUE first run — gated on a persistent, out-of-Room
            // marker (review §5). Without it, deleting the LAST board (or restoring an empty backup)
            // leaves boardCount()==0 and the next launch would reseed samples over the user's
            // deliberate empty state. The marker is set after the first init either way, so an
            // existing user (boards already present) is never reseeded. consumeReseedPending() must
            // run here (UX-P2-16) — it is the one call site that decides whether to reseed, and it
            // consumes the flag exactly once regardless of what isSeeded() alone would answer.
            if (onboarding.consumeReseedPending() || !onboarding.isSeeded()) {
                if (dao.boardCount() == 0) {
                    val entities = seed.boards().toSeedEntities()
                    dao.seed(
                        entities.boards,
                        entities.tiers,
                        entities.catalogRefs,
                        entities.teas,
                        entities.placements,
                        entities.flavors,
                        entities.purchases,
                        entities.photos,
                    )
                }
                onboarding.markSeeded()
            }
            // App-open orphan sweep (review 2026-06-18): drop any photo file that no DB row
            // references — e.g. left by a crash between copy-in and row-insert, or an older import
            // before reconcile existed. It can in principle overlap a concurrent addPhoto (e.g. a
            // process-death restore straight onto the edit screen), so reconcile itself protects an
            // in-flight copy via a recent-file grace window (see PhotoStore.reconcile). Best-effort.
            runCatching {
                val known = dao.allPhotos().map { it.uri }.filter { it.startsWith("/") }.toSet()
                photoStore.reconcile(known)
            }.onFailure { Log.w("TeaBoardRepository", "App-open photo reconcile failed", it) }
        }
    }

    fun board(boardId: String): Board? = boards.value.firstOrNull { it.id == boardId }

    /**
     * Resolves the user-tea by id. Walks the in-memory boards first (placement-side cache, free
     * if the tea sits on at least one board), then falls back to a DB read so a tea with zero
     * placements (e.g. removed from every board but not deleted) still resolves on the detail
     * and edit screens.
     */
    suspend fun tea(teaId: String): Tea? {
        boards.value.forEach { board ->
            val hit = (board.placements.values.flatten() + board.unranked).firstOrNull { it.tea.id == teaId }
            if (hit != null) return hit.tea
        }
        return dao.loadTea(teaId)?.toDomain()
    }

    /**
     * Reactive single-tea read for the edit screen's photo strip (review 2026-06-19). Unlike [tea]
     * (a one-shot snapshot read off the boards cache), this is a Room Flow, so adding or removing a
     * photo refreshes the strip even for a tea with zero board placements — which never shows up in
     * [boards]. Emits null if the tea is deleted.
     */
    fun observeTea(teaId: String): Flow<Tea?> = dao.observeTea(teaId).map { it?.toDomain() }

    /**
     * Counts how many boards the user-tea currently sits on. Drives the "Изменения видны во
     * всех подборках" hint on the edit screen — only shown when this is greater than 1.
     */
    suspend fun placementCountForTea(teaId: String): Int = dao.placementCountForTea(teaId)

    /**
     * Creates a new board with [label] (trimmed; blank is a no-op returning null) and seeds it
     * with the tiers prescribed by [template]. Position is the next slot at the end of the boards
     * list. Returns the new board id, or null if [label] was blank.
     */
    suspend fun createBoard(label: String, template: TierTemplate): String? {
        val clean = label.trim().ifEmpty { return null }
        val boardId = "board-${UUID.randomUUID().toString().take(8)}"
        val position = boards.value.size
        val boardEntity = BoardEntity(id = boardId, name = clean, position = position, createdAtEpochMs = clock())
        val tierEntities = template.seedTiers(boardId).map { tier ->
            TierEntity(
                id = tier.id,
                boardId = boardId,
                label = tier.label,
                position = tier.position,
                colorArgb = tier.colorArgb,
            )
        }
        dao.createBoardWithTiers(boardEntity, tierEntities)
        return boardId
    }

    /** Renames a board; blank names are ignored so a board always keeps a usable title. No-op if unknown. */
    suspend fun renameBoard(boardId: String, name: String) {
        val clean = name.trim().ifEmpty { return }
        if (board(boardId) == null) return
        dao.updateBoardName(boardId, clean)
    }

    /**
     * Deletes a whole board (tier-list). Its tiers + placements cascade via FK; the shared teas
     * themselves persist (they live in the collection independent of any board, #42) — deleting a
     * board removes only its tier arrangement, not the teas. Returns a [DeletedBoard] snapshot (or
     * null if the board was unknown) so the caller can offer an Undo. The snapshot reuses the
     * export reads (board + its tiers + its placements), filtered to the board in Kotlin.
     */
    suspend fun deleteBoard(boardId: String): DeletedBoard? {
        val board = dao.allBoards().firstOrNull { it.id == boardId } ?: return null
        val tiers = dao.allTiers().filter { it.boardId == boardId }
        val placements = dao.allPlacements().filter { it.boardId == boardId }
        dao.deleteBoardRow(boardId)
        return DeletedBoard(board, tiers, placements)
    }

    /** Re-inserts a board removed by [deleteBoard] from its [DeletedBoard] snapshot (Undo). */
    suspend fun restoreBoard(deleted: DeletedBoard) {
        dao.restoreBoard(deleted.board, deleted.tiers, deleted.placements)
    }

    /**
     * Adds a placement of [tea] on [boardId] (decisions.md #42, #132). A new tea reuses an existing
     * user-tea ONLY when it shares a catalog ref; a custom add always inserts a fresh user-tea, so a
     * same-named second sample keeps its own typed fields instead of silently collapsing into the
     * first (UX3-P0-1). [forceNew] ("add another sample") bypasses even the catalog reuse. With a
     * known [tierId] the placement joins that tier; an unknown tier (or null) lands it in the unranked
     * tray. Returns the resolved user-tea id (existing or freshly-created) plus whether a new row was
     * inserted — the caller only kicks off background enrichment for a genuinely new tea (#21). Null
     * when [boardId] is unknown (and nothing was written).
     */
    suspend fun addTea(boardId: String, tea: Tea, tierId: String?, forceNew: Boolean = false): AddedTea? =
        addTeaLock.withLock { addTeaLocked(boardId, tea, tierId, forceNew) }

    private suspend fun addTeaLocked(boardId: String, tea: Tea, tierId: String?, forceNew: Boolean): AddedTea? {
        val board = board(boardId) ?: return null
        val resolvedTier = tierId?.takeIf { id -> board.tiers.any { it.id == id } }
        // Reuse ONLY by catalog identity (decision #132 / v7 finding #17). forceNew ("add another
        // sample") bypasses even that; a custom add never reuses, so a same-named tea becomes an
        // independent sample instead of silently discarding the second add's typed fields (UX3-P0-1).
        val existingTeaId = if (forceNew) null else resolveCatalogReuse(tea)

        // The board invariant forbids the same user-tea twice on one board (UNIQUE(boardId, teaId)).
        // If the resolved tea is already placed here (re-adding a catalog-matched tea), adding again
        // is an idempotent no-op rather than a swallowed constraint-violation crash.
        if (existingTeaId != null && dao.placementExists(boardId, existingTeaId)) {
            return AddedTea(teaId = existingTeaId, created = false)
        }

        // Always generate a fresh teaId for new teas: the candidate id from the form is a
        // throwaway UUID, but a sample/test caller may pass a sticky id and we don't want
        // to risk a PK collision — the placement is the user-visible handle anyway.
        val teaIdToPlace = existingTeaId ?: "tea-${UUID.randomUUID()}"
        val teaToInsert = if (existingTeaId == null) tea.copy(id = teaIdToPlace).toEntities(nowMs = clock()) else null

        val placementId = "placement-${UUID.randomUUID()}"
        val position = dao.nextPlacementPosition(boardId)
        val placementEntity = PlacementEntity(
            id = placementId,
            boardId = boardId,
            teaId = teaIdToPlace,
            tierId = resolvedTier,
            position = position,
        )
        dao.addTea(
            tea = teaToInsert?.tea,
            flavors = teaToInsert?.flavors.orEmpty(),
            purchases = teaToInsert?.purchases.orEmpty(),
            placement = placementEntity,
        )
        return AddedTea(teaId = teaIdToPlace, created = existingTeaId == null)
    }

    /**
     * Places an EXISTING user-tea onto [boardId]'s unranked tray (UX3-P1-1) — the explicit
     * "add to board" path for a tea with no placement (removed from every board, or stranded by a
     * deleted board). Unlike [addTea] this never resolves-or-creates: it reuses [teaId] exactly, so
     * it can never duplicate the tea. Idempotent if the tea already sits on the board. Returns whether
     * the tea is now on the board — false only for an unknown board or tea. Locked like [addTea] so the
     * exists-check and insert can't race a concurrent add into a UNIQUE(boardId, teaId) violation.
     */
    suspend fun placeExistingTeaOnBoard(boardId: String, teaId: String): Boolean = addTeaLock.withLock {
        if (board(boardId) == null) return@withLock false
        if (dao.loadTeaRow(teaId) == null) return@withLock false
        if (dao.placementExists(boardId, teaId)) return@withLock true
        dao.insertPlacements(
            listOf(
                PlacementEntity(
                    id = "placement-${UUID.randomUUID()}",
                    boardId = boardId,
                    teaId = teaId,
                    tierId = null,
                    position = dao.nextPlacementPosition(boardId),
                ),
            ),
        )
        true
    }

    /**
     * Drag-to-rank: moves [placementId] within [boardId] to [targetTierId] (null = the unranked
     * tray) at [targetIndex], the slot among the *other* placements in the target group. An
     * unknown tier falls back to the tray. No-op when the board or placement is unknown, or
     * the placement would not change.
     */
    suspend fun moveTea(boardId: String, placementId: String, targetTierId: String?, targetIndex: Int) {
        val board = board(boardId) ?: return
        val moves = computeMovePlacements(board, placementId, targetTierId, targetIndex)
        if (moves.isNotEmpty()) dao.applyPlacements(moves)
    }

    /**
     * Removes a single placement (one tea on one board); the user-tea row stays so it remains
     * visible on every other board it sits on. No-op when the placement is unknown — the DB
     * delete is idempotent so we don't bother validating against the current snapshot.
     */
    suspend fun removePlacement(placementId: String): PlacementEntity? {
        val removed = dao.loadPlacement(placementId)
        dao.removePlacement(placementId)
        return removed
    }

    /**
     * Re-inserts a placement removed by [removePlacement], landing its tea back on the same board,
     * tier, and slot (the stored `position` preserves the original order). Backs the "Undo" action
     * on the remove snackbar. The undo's intent is "put this tea back on the board": if the user
     * already re-added it in the meantime, the (boardId, teaId) row exists and re-inserting would
     * violate the UNIQUE index — the tea is already back, so the undo is a no-op.
     */
    suspend fun restorePlacement(placement: PlacementEntity) {
        if (dao.placementExists(placement.boardId, placement.teaId)) return
        dao.insertPlacements(listOf(placement))
    }

    /**
     * Deletes the user-tea everywhere: removes the tea row and (via FK cascade) every placement on
     * every board, plus its flavors, purchases, and photo rows. Returns a [DeletedTea] snapshot (or
     * null if the tea was unknown) so the caller can offer an Undo; the snapshot reuses the export
     * reads filtered to this tea.
     *
     * The photo *files* on disk are deliberately NOT deleted here — an Undo re-references them. The
     * files orphaned by a delete the user does not undo are reclaimed by the app-open orphan sweep
     * (see [init]); this trades an immediate file delete for a recoverable one.
     */
    suspend fun deleteTea(teaId: String): DeletedTea? {
        val (sample, placements) = dao.takeTea(teaId) ?: return null
        return DeletedTea(sample.tea, sample.flavors, sample.purchases, placements, sample.photos, sample.tastings)
    }

    suspend fun updateStock(id: String, stock: Inventory) {
        check(dao.updateStock(id, stock.status?.name, stock.initialMg, stock.remainingMg, stock.paidKopecks) == 1)
    }

    suspend fun recordTasting(id: String, entry: Tasting, editing: Boolean, use: StockUse? = null) {
        when {
            editing -> {
                require(use == null)
                check(dao.editTasting(id, entry.id, entry.rating, entry.brewing, entry.note) == 1)
            }
            use != null -> dao.recordWithStock(entry.entity(id), use)
            else -> dao.insertTastings(listOf(entry.entity(id)))
        }
    }

    suspend fun removeTasting(id: String, entryId: String) {
        check(dao.removeTasting(id, entryId) == 1)
    }

    /** Re-inserts a tea removed by [deleteTea] from its [DeletedTea] snapshot (Undo). */
    suspend fun restoreTea(deleted: DeletedTea) {
        dao.restoreTea(deleted.tea, deleted.flavors, deleted.purchases, deleted.placements, deleted.photos, deleted.tastings)
    }

    /**
     * Adds a new user photo to [teaId]. Copies the bytes via [PhotoStore] (which lands them
     * under the app-private dir, decisions.md #43), then inserts the row at the next position.
     * Returns [AddPhotoResult.Added] with the new photo id, or the specific failure reason
     * (UX-P1-1) if the copy failed — no row is written so a botched pick never half-creates a
     * placement. [AddPhotoResult.Failed] also covers an unknown [teaId].
     */
    suspend fun addPhoto(teaId: String, source: Uri): AddPhotoResult {
        if (dao.loadTea(teaId) == null) return AddPhotoResult.Failed
        return when (val copy = photoStore.copyIn(source)) {
            is PhotoCopyResult.Success -> {
                val photoId = "photo-${UUID.randomUUID()}"
                dao.addPhoto(
                    PhotoEntity(
                        id = photoId,
                        teaId = teaId,
                        uri = copy.path,
                        // position is recomputed inside dao.addPhoto's own @Transaction, atomically
                        // with the insert — see its doc for why a separate read here raced.
                        position = 0,
                        source = PhotoSource.USER.name,
                        license = null,
                        sourceUrl = null,
                        createdAtEpochMs = clock(),
                    ),
                )
                AddPhotoResult.Added(photoId)
            }
            PhotoCopyResult.TooLarge -> AddPhotoResult.TooLarge
            PhotoCopyResult.OutOfSpace -> AddPhotoResult.OutOfSpace
            PhotoCopyResult.Failed -> AddPhotoResult.Failed
        }
    }

    /**
     * Removes a single photo: deletes the DB row and renumbers the survivors so positions
     * stay 0..n. The file delete on disk is best-effort and runs *outside* the @Transaction
     * so SQLite doesn't hold its write lock through filesystem I/O.
     */
    suspend fun removePhoto(teaId: String, photoId: String) {
        val path = dao.loadPhotoUri(photoId) ?: return
        val survivors = dao.loadPhotos(teaId)
            .filter { it.id != photoId }
            .mapIndexed { index, row -> PhotoPosition(row.id, index) }
        dao.removePhoto(photoId, survivors)
        if (path.startsWith("/")) runCatching { photoStore.delete(path) }
    }

    /**
     * Reorders the photos on [teaId] to match [orderedPhotoIds]. Drops unknown ids, appends
     * any of the tea's photos the request omitted, and renumbers contiguously. No-op when the
     * resulting order matches the current one.
     */
    suspend fun reorderPhotos(teaId: String, orderedPhotoIds: List<String>) {
        val current = dao.loadPhotos(teaId)
        if (current.isEmpty()) return
        val positions = computePhotoPositions(current.map(PhotoEntity::id), orderedPhotoIds)
        if (positions.isNotEmpty()) dao.applyPhotoPositions(positions)
    }

    /** Appends a new tier (default ramp color) to the end of [boardId]'s tier list. */
    suspend fun addTier(boardId: String, label: String) {
        val clean = label.trim().ifEmpty { return }
        if (board(boardId) == null) return
        val position = dao.nextTierPosition(boardId)
        dao.insertTiers(
            listOf(TierEntity(id = "tier-${UUID.randomUUID()}", boardId = boardId, label = clean, position = position, colorArgb = null)),
        )
    }

    /** Renames a tier; blank labels are ignored so a tier always keeps a usable label. */
    suspend fun renameTier(boardId: String, tierId: String, label: String) {
        val clean = label.trim().ifEmpty { return }
        if (board(boardId)?.hasTier(tierId) != true) return
        dao.updateTierLabel(tierId, clean)
    }

    /** Sets a tier's color override, or clears it ([colorArgb] null) to fall back to the ramp. */
    suspend fun setTierColor(boardId: String, tierId: String, colorArgb: Long?) {
        if (board(boardId)?.hasTier(tierId) != true) return
        dao.updateTierColor(tierId, colorArgb)
    }

    /** Reorders the board's tiers to match [orderedTierIds]; a no-op when nothing changes. */
    suspend fun reorderTiers(boardId: String, orderedTierIds: List<String>) {
        val board = board(boardId) ?: return
        val positions = computeTierPositions(board, orderedTierIds)
        if (positions.isNotEmpty()) dao.reorderTiers(positions)
    }

    /**
     * Removes a tier and drops its placements into the unranked tray (open item #11). Returns a
     * [DeletedTier] snapshot (or null if the board/tier was unknown) so the caller can offer an
     * Undo — captured BEFORE the reassignment so each placement keeps its original tier + slot.
     */
    suspend fun removeTier(boardId: String, tierId: String): DeletedTier? {
        val board = board(boardId) ?: return null
        if (!board.hasTier(tierId)) return null
        val tier = dao.allTiers().firstOrNull { it.id == tierId } ?: return null
        val placements = dao.allPlacements().filter { it.tierId == tierId }
        dao.removeTier(tierId, computeTrayReassignment(board, tierId))
        return DeletedTier(tier, placements)
    }

    /** Re-inserts a tier removed by [removeTier] and returns its placements to it (Undo). */
    suspend fun restoreTier(deleted: DeletedTier) {
        dao.restoreTier(deleted.tier, deleted.placements.map { PlacementMove(it.id, it.tierId, it.position) })
    }

    /**
     * Rewrites the editable fields and child rows (flavors, purchases) of [teaId]. The DAO
     * never touches placements, so editing the form ripples to every board the tea is on
     * without moving any of them. No-op when the tea is unknown.
     *
     * [original] is the pristine snapshot the caller's form was seeded from, used to guard against
     * the UX2-P0-1 lost-update race with a concurrent enrichment patch (see [TeaDao.updateTea]).
     * Pass it whenever the caller actually has one (an edit-in-progress form); omit it only for a
     * one-shot overwrite with no prior snapshot to diff against.
     */
    suspend fun updateTea(teaId: String, tea: Tea, original: Tea? = null) {
        if (tea(teaId) == null) return
        // toEntities also rebuilds a TeaEntity, but the DAO @Transaction only reads the scalar
        // columns we pass explicitly and never writes the entity itself, so we just need
        // flavor + purchase rows keyed by teaId.
        val entities = tea.toEntities(rowId = teaId)
        dao.updateTea(
            teaId = teaId,
            edited = tea.toMergeFields(),
            original = original?.toMergeFields(),
            notes = tea.notes,
            vendor = tea.vendor,
            product = tea.product,
            harvestYear = tea.harvestYear,
            batch = tea.batch,
            grade = tea.grade,
            flavors = entities.flavors,
            purchases = entities.purchases,
        )
    }

    /**
     * Rewrites only [teaId]'s flavor rows (UX2-P0-2) — used by "use reference as my rating," which
     * must not round-trip the whole [Tea] through [updateTea] from a StateFlow snapshot that can go
     * stale the moment a concurrent edit or enrichment patch lands.
     */
    suspend fun updateFlavor(teaId: String, flavor: List<FlavorScore>) {
        if (tea(teaId) == null) return
        dao.updateFlavors(teaId, flavor.toFlavorEntities(teaId))
    }

    private fun Tea.toMergeFields() = TeaMergeFields(nameRu, nameZh, pinyin, nameEn, type.name, origin)

    /**
     * The existing user-tea sharing [candidate]'s catalog ref, if any — the ONLY default reuse path
     * (decision #132 / v7 finding #17). Two adds of the same catalog tea, even with differently-typed
     * names, resolve to one user-tea; a custom add (no catalog id) never reuses and always creates a
     * new sample, so it can never silently drop the second add's typed fields (UX3-P0-1).
     */
    private suspend fun resolveCatalogReuse(candidate: Tea): String? =
        candidate.catalogTeaId?.let { id -> dao.findTeaIdByCatalogId(id) }

    /**
     * Whether saving [candidate] as a new custom sample would duplicate a name the user already has —
     * the non-blocking dedup suggestion of decision #132 (never a merge). True only when there is no
     * catalog reuse AND an existing user-tea shares the name in any locale; the add form shows a hint
     * so an accidental re-type is visible, but the sample is still created independently.
     */
    suspend fun wouldDuplicateName(candidate: Tea): Boolean =
        resolveCatalogReuse(candidate) == null && nameMatchExists(candidate)

    /**
     * Whether an existing user-tea already carries [candidate]'s name. Picks the first non-blank match
     * field in priority `nameRu` → `nameZh` → `pinyin`, then checks any row whose same field equals it.
     *
     * The match is done in Kotlin rather than SQLite because SQLite's built-in `LOWER` is ASCII-only
     * and would never lower-case Russian uppercase letters; pulling the (small) name set into memory
     * keeps the rule correct without an ICU build.
     */
    private suspend fun nameMatchExists(candidate: Tea): Boolean {
        val candidateKey = candidate.matchKey() ?: return false
        return dao.loadTeaMatchKeys().any { row -> row.matches(candidateKey) }
    }
}

private fun Board.hasTier(tierId: String): Boolean = tiers.any { it.id == tierId }

/**
 * The first non-blank name field of a tea, used for resolve-or-create matching. The order
 * (`nameRu` → `nameZh` → `pinyin`) is also the priority the matcher walks.
 */
private sealed class MatchKey {
    abstract val value: String

    data class Ru(override val value: String) : MatchKey()
    data class Zh(override val value: String) : MatchKey()
    data class Py(override val value: String) : MatchKey()
}

private fun Tea.matchKey(): MatchKey? {
    nameRu?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { return MatchKey.Ru(it) }
    nameZh?.trim()?.takeIf { it.isNotEmpty() }?.let { return MatchKey.Zh(it) }
    pinyin?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { return MatchKey.Py(it) }
    return null
}

private fun TeaMatchKeyRow.matches(candidate: MatchKey): Boolean = when (candidate) {
    // A Latin-script candidate (a typed ru name, or a pinyin) also matches an existing row's enriched
    // English name, so "Tieguanyin" dedups against a row catalog-enriched with that nameEn instead of
    // becoming a second card (review F6). Still exact full-string, so low false-match.
    is MatchKey.Ru -> nameRu?.trim()?.lowercase() == candidate.value || matchesEn(candidate.value)
    is MatchKey.Zh -> nameZh?.trim() == candidate.value
    is MatchKey.Py -> pinyin?.trim()?.lowercase() == candidate.value || matchesEn(candidate.value)
}

private fun TeaMatchKeyRow.matchesEn(value: String): Boolean =
    nameEn?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } == value

/**
 * Pure reorder math for [TeaBoardRepository.moveTea], split out so it is unit-testable without
 * a DAO. Removes [placementId] from its current group, inserts it into the target group (an
 * unknown tier becomes the tray) at [targetIndex] clamped into range, and returns contiguous
 * 0..n positions for every placement in the affected group(s). Ordering within a group is all
 * that matters — [BoardWithChildren.toDomain] sorts by position inside each group — so only
 * touched groups are renumbered. Returns empty when the move changes nothing (placement
 * absent, or already at that exact slot).
 */
internal fun computeMovePlacements(
    board: Board,
    placementId: String,
    targetTierId: String?,
    targetIndex: Int,
): List<PlacementMove> {
    val target = if (targetTierId != null && board.tiers.any { tier -> tier.id == targetTierId }) targetTierId else null

    val groups = LinkedHashMap<String?, MutableList<String>>()
    board.tiers.forEach { tier ->
        groups[tier.id] = board.placements[tier.id].orEmpty().map { it.placementId }.toMutableList()
    }
    groups[null] = board.unranked.map { it.placementId }.toMutableList()

    // Resolve the source entry before reading its key: the tray's key is null, so an elvis on
    // `?.key` would treat "placement sits in the tray" the same as "placement not found".
    val sourceEntry = groups.entries.firstOrNull { it.value.contains(placementId) } ?: return emptyList()
    val sourceKey = sourceEntry.key
    val sourceList = sourceEntry.value
    val sourceIndex = sourceList.indexOf(placementId)
    sourceList.remove(placementId)

    val targetList = groups.getValue(target)
    val index = targetIndex.coerceIn(0, targetList.size)
    if (sourceKey == target && index == sourceIndex) return emptyList()
    targetList.add(index, placementId)

    return setOf(sourceKey, target).flatMap { key ->
        groups.getValue(key).mapIndexed { position, id -> PlacementMove(id, key, position) }
    }
}

/**
 * Pure reorder math for [TeaBoardRepository.reorderTiers]. Keeps the requested order (dropping
 * unknown ids), then appends any board tiers the request omitted, and renumbers to contiguous
 * 0..n. Returns empty when the resulting order already matches the board, so an idle drop writes
 * nothing.
 */
internal fun computeTierPositions(board: Board, orderedTierIds: List<String>): List<TierPosition> {
    val known = board.tiers.map { it.id }.toSet()
    val requested = orderedTierIds.filter { it in known }.distinct()
    val full = requested + board.tiers.map { it.id }.filterNot { it in requested }
    val current = board.tiers.sortedBy { it.position }.map { it.id }
    if (full == current) return emptyList()
    return full.mapIndexed { index, id -> TierPosition(id, index) }
}

/**
 * Pure helper for [TeaBoardRepository.removeTier]: the removed tier's placements join the
 * unranked tray after the placements already there, and the whole tray is renumbered to
 * contiguous 0..n so positions never collide. Empty when the tier holds no placements (the
 * tier is then simply deleted).
 */
internal fun computeTrayReassignment(board: Board, removedTierId: String): List<PlacementMove> {
    val removed = board.placements[removedTierId].orEmpty().map { it.placementId }
    if (removed.isEmpty()) return emptyList()
    val trayOrder = board.unranked.map { it.placementId } + removed
    return trayOrder.mapIndexed { position, id -> PlacementMove(id, null, position) }
}

/**
 * Pure reorder math for [TeaBoardRepository.reorderPhotos]. Drops unknown ids from the
 * request, appends any tea-side photos the request omitted (in their current relative order),
 * and renumbers contiguously to 0..n. Returns empty when the resulting order already matches
 * [currentOrder] so an idle drop writes nothing.
 */
internal fun computePhotoPositions(
    currentOrder: List<String>,
    requestedOrder: List<String>,
): List<PhotoPosition> {
    val known = currentOrder.toSet()
    val requested = requestedOrder.filter { it in known }.distinct()
    val full = requested + currentOrder.filterNot { it in requested }
    if (full == currentOrder) return emptyList()
    return full.mapIndexed { index, id -> PhotoPosition(id, index) }
}
