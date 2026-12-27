package com.macsia.teatiers.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration

/**
 * v3 (photos reopening, decisions.md #43): adds a `tea_photos` table for the per-user-tea
 * photo list. Like v1→v2 (#42), v2→v3 is destructive: callers configure
 * `fallbackToDestructiveMigration` on the builder so the older data is dropped on first
 * launch and the sample provider reseeds. Acceptable pre-launch; a real Migration(2, 3)
 * (and the still-pending Migration(1, 2)) become mandatory the moment we ship to a real user.
 *
 * v4 (catalog integration, M3): adds the `catalog_cache` table — read-only shared-catalog rows
 * cached for offline search reuse (plan §4b). Still destructive on bump (pre-launch).
 *
 * v5 (M4 enrichment): adds `teas.catalogTeaId` + `teas.enrichmentState` for the optimistic
 * background catalog enrichment (#21/#28). Still destructive on bump (pre-launch).
 *
 * v6 (second-pass review): UNIQUE index on `teas.catalogTeaId` so catalog identity is a schema-level
 * invariant (NULLs stay distinct → custom teas unaffected).
 *
 * **v7 (tea/sample split, decision #132):** `teas` → [TeaSampleEntity] (`tea_samples`); the canonical
 * catalog identity moves to [CatalogRefEntity] (`catalog_refs`); the v6 `UNIQUE(catalogTeaId)` is gone
 * so many samples may share one ref (P1-1), and `nameRu` is nullable (P1-2). See [MIGRATION_6_7].
 *
 * **v8 (catalog dual-key, #137-C2):** Adds the nullable `catalog_refs.catalogPublicId` (the durable server UUID) next to the
 * legacy Long `id` — additive, no data touched. See [MIGRATION_7_8]; proved lossless by
 * TeaDatabaseMigrationTest.
 *
 * **v9 (created-at, R4-F-1):** adds the nullable `tea_samples.createdAtEpochMs` and
 * `boards.createdAtEpochMs` (wall-clock ms, stamped at insert) so the collection can be sorted by
 * "recently added" and a future activity/stats view has a timestamp to work from. Additive — no
 * existing row is read or rewritten. See [MIGRATION_8_9].
 */
@Database(
    entities = [
        BoardEntity::class,
        TierEntity::class,
        TeaSampleEntity::class,
        TastingEntity::class,
        CatalogRefEntity::class,
        PlacementEntity::class,
        FlavorEntity::class,
        PurchaseLocationEntity::class,
        PhotoEntity::class,
        CatalogCacheEntity::class,
    ],
    version = 10,
    exportSchema = true,
)
abstract class TeaDatabase : RoomDatabase() {
    abstract fun teaDao(): TeaDao
    abstract fun catalogDao(): CatalogDao
}

/**
 * v7→v8: add the nullable `catalogPublicId` to `catalog_refs` (the durable server UUID; the Long
 * `id` stays as the legacy fallback). Purely additive — no existing row is read or rewritten, so it
 * is lossless by construction. Wired in [com.macsia.teatiers.di.AppModule]; tested in
 * TeaDatabaseMigrationTest.
 */
val MIGRATION_7_8 = Migration(7, 8) { db ->
    db.execSQL("ALTER TABLE catalog_refs ADD COLUMN catalogPublicId TEXT")
}

/**
 * v8→v9 (R4-F-1): add the nullable `createdAtEpochMs` to `tea_samples` and `boards`. Purely additive
 * — existing rows get NULL (no known creation time) and are simply ordered last by the "recently
 * added" sort. Wired in [com.macsia.teatiers.di.AppModule]; tested in TeaDatabaseMigrationTest.
 */
val MIGRATION_8_9 = Migration(8, 9) { db ->
    db.execSQL("ALTER TABLE tea_samples ADD COLUMN createdAtEpochMs INTEGER")
    db.execSQL("ALTER TABLE boards ADD COLUMN createdAtEpochMs INTEGER")
}

/** Old samples have unknown stock. Existing notes are not dated tasting events. */
val MIGRATION_9_10 = Migration(9, 10) { db ->
    db.execSQL("ALTER TABLE tea_samples ADD COLUMN status TEXT")
    db.execSQL("ALTER TABLE tea_samples ADD COLUMN initialMg INTEGER")
    db.execSQL("ALTER TABLE tea_samples ADD COLUMN remainingMg INTEGER")
    db.execSQL("ALTER TABLE tea_samples ADD COLUMN paidKopecks INTEGER")
    db.execSQL("CREATE TABLE tastings (id TEXT NOT NULL PRIMARY KEY, teaId TEXT NOT NULL, " +
        "tastedAt INTEGER NOT NULL, rating INTEGER NOT NULL, brewing TEXT NOT NULL, note TEXT NOT NULL, " +
        "FOREIGN KEY(teaId) REFERENCES tea_samples(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
    db.execSQL("CREATE INDEX index_tastings_teaId ON tastings(teaId)")
}
