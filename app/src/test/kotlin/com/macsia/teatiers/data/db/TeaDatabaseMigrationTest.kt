package com.macsia.teatiers.data.db

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import androidx.room.testing.MigrationTestHelper
import com.macsia.teatiers.di.AppModule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Room schema/migration tests, run on the JVM under Robolectric (decision #130 / review P1-4).
 * Actions has no emulator and there's no local device, so these run in the unit-test suite
 * (`./gradlew testDebugUnitTest`, the `check` gate).
 *
 * Test the shipped v6 upgrade and the FK invariants
 * the split relies on actually hold on Robolectric's SQLite: CASCADE delete of a sample's children,
 * rejection of orphan links, and `ON DELETE SET NULL` so evicting a catalog ref never deletes a
 * sample (P1-1).
 *
 * **v7→v8 (catalog dual-key, #137-C2)** is the FIRST real `Migration` off the durable baseline:
 * [v7_to_v8_addsCatalogPublicId_lossless] seeds a v7 row, migrates, and proves no data is dropped and
 * the new column lands nullable (lazily backfilled at runtime, not by the migration).
 *
 * **v8→v9 (created-at, R4-F-1)** adds nullable `createdAtEpochMs` to `tea_samples` + `boards`:
 * [v8_to_v9_addsCreatedAt_lossless] proves it's lossless and the new columns land NULL for existing rows.
 *
 * MigrationTestHelper reads the exported schemas from the merged debug assets (wired in
 * build.gradle.kts via `sourceSets["debug"].assets.srcDir("schemas")` + `unitTests.isIncludeAndroidResources
 * = true`). AndroidJUnit4 delegates to Robolectric on the JVM; junit-vintage-engine runs it on the
 * JUnit 5 platform. SDK is pinned to 35 (Robolectric 4.15.1's max on JDK 17); the plain Application
 * skips Hilt — a schema test needs neither DI nor a specific API level.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class TeaDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        TeaDatabase::class.java,
    )

    @Test
    fun externalCollectionReaderMatchesCurrentSchema() {
        // Coordinate schema changes with the optional read-only collection exporter.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, TeaDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val sqlite = db.openHelper.writableDatabase
            assertEquals(10, sqlite.version)
            sqlite.query("SELECT identity_hash FROM room_master_table WHERE id=42").use { row ->
                check(row.moveToFirst())
                assertEquals("03c97f890a71de032e297df3da676de1", row.getString(0))
            }
            assertEquals(3, com.macsia.teatiers.data.backup.BACKUP_FORMAT_VERSION)
        } finally { db.close() }
    }

    @Test
    fun upgradePreservesNotesAndCascadesOnlyTheDeletedSample() {
        helper.createDatabase(TEST_DB, 9).use { db ->
            db.execSQL("INSERT INTO tea_samples(id,nameRu,type,notes,enrichmentState) VALUES('t','Чай','BLACK','Мёд','NONE')")
        }
        helper.runMigrationsAndValidate(TEST_DB, 10, true, MIGRATION_9_10).use { db ->
            db.query("SELECT notes,status,initialMg,remainingMg,paidKopecks FROM tea_samples").use {
                check(it.moveToFirst() && it.getString(0) == "Мёд" && (1..4).all { i -> it.isNull(i) })
            }
            db.execSQL("PRAGMA foreign_keys=ON")
            db.execSQL("INSERT INTO tastings VALUES('one','t',100,4,'90 °C','茶')")
            db.execSQL("DELETE FROM tea_samples WHERE id='t'")
            db.query("SELECT COUNT(*) FROM tastings").use { check(it.moveToFirst() && it.getInt(0) == 0) }
        }
    }

    @Test
    fun v7_schema_createsAndValidates() {
        // Proves the committed 7.json is valid and the DB opens + validates at v7 — the baseline every
        // future Migration(7, N) test extends.
        helper.createDatabase(TEST_DB, 7).close()
        helper.runMigrationsAndValidate(TEST_DB, 7, true).close()
    }

    @Test
    fun v6_to_v9_preservesPersonalCollection() {
        assertEquals(listOf(1, 2, 3, 4, 5), AppModule.DESTRUCTIVE_RESET_FROM.toList())
        helper.createDatabase(TEST_DB, 6).use { db ->
            db.execSQL("INSERT INTO boards VALUES ('b','My board',0)")
            db.execSQL("INSERT INTO tiers VALUES ('s','b','S',0,NULL)")
            db.execSQL("INSERT INTO teas(id,nameRu,type,notes,catalogTeaId,enrichmentState) " +
                "VALUES ('t','Чай','RED','茶',42,'DONE'),('u','Другой','RED',NULL,NULL,'NONE')")
            db.execSQL("INSERT INTO placements VALUES ('p','b','t','s',0)")
            db.execSQL("INSERT INTO tea_flavors VALUES ('t','SWEETNESS',3,0)")
            db.execSQL("INSERT INTO purchase_locations VALUES ('l','t',0,'TEXT',NULL,'Shop')")
            db.execSQL("INSERT INTO tea_photos VALUES ('f','t','/photo.jpg',0,'USER',NULL,NULL,1)")
        }
        helper.runMigrationsAndValidate(TEST_DB, 9, true, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9).use { db ->
            db.query("SELECT COUNT(*) FROM tea_samples").use { it.moveToFirst(); assertEquals(2, it.getInt(0)) }
            db.query(
                "SELECT notes,uri,value,intensity,tierId FROM tea_samples t JOIN catalog_refs c ON c.id=t.catalogTeaId " +
                    "JOIN tea_photos f ON f.teaId=t.id JOIN purchase_locations l ON l.teaId=t.id " +
                    "JOIN tea_flavors a ON a.teaId=t.id JOIN placements p ON p.teaId=t.id",
            ).use {
                assertEquals(true, it.moveToFirst())
                assertEquals(listOf("茶", "/photo.jpg", "Shop", "3", "s"), (0..4).map(it::getString))
            }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }

    @Test
    fun v7_to_v8_addsCatalogPublicId_lossless() {
        // First migration off the v7 baseline (#137-C2). Seed a fully-populated catalog_refs row at v7,
        // run Migration(7,8), and prove it's lossless: every column round-trips and the new
        // catalogPublicId lands NULL (backfill is lazy at runtime — the migration never touches data).
        helper.createDatabase(TEST_DB, 7).use { db ->
            db.execSQL(
                "INSERT INTO catalog_refs (id, type, brand, shortBlurb, fetchedAtEpochMs) " +
                    "VALUES (42, 'OOLONG', 'Acme', 'a roasted oolong', 123)",
            )
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, 8, true, MIGRATION_7_8)
        db.query(
            "SELECT type, brand, shortBlurb, fetchedAtEpochMs, catalogPublicId FROM catalog_refs WHERE id = 42",
        ).use { c ->
            assertEquals("the v7 ref survives the migration", 1, c.count)
            c.moveToFirst()
            assertEquals("type preserved", "OOLONG", c.getString(0))
            assertEquals("brand preserved", "Acme", c.getString(1))
            assertEquals("blurb preserved", "a roasted oolong", c.getString(2))
            assertEquals("fetchedAt preserved", 123L, c.getLong(3))
            assertEquals("new column backfills lazily, so it's NULL right after migrate", true, c.isNull(4))
        }
        db.close()
    }

    @Test
    fun v8_to_v9_addsCreatedAt_lossless() {
        // Additive created-at migration (R4-F-1). Seed a v8 sample + board, run Migration(8,9), and
        // prove it's lossless: existing columns round-trip and the new createdAtEpochMs lands NULL on
        // both tables (stamped only for rows inserted after the bump — the migration never backfills).
        helper.createDatabase(TEST_DB, 8).use { db ->
            db.execSQL(
                "INSERT INTO tea_samples (id, nameRu, type, enrichmentState) " +
                    "VALUES ('t1', 'Да Хун Пао', 'OOLONG', 'DONE')",
            )
            db.execSQL("INSERT INTO boards (id, name, position) VALUES ('b1', 'Любимое', 3)")
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, 9, true, MIGRATION_8_9)
        db.query("SELECT nameRu, type, enrichmentState, createdAtEpochMs FROM tea_samples WHERE id = 't1'").use { c ->
            assertEquals("the v8 sample survives the migration", 1, c.count)
            c.moveToFirst()
            assertEquals("nameRu preserved", "Да Хун Пао", c.getString(0))
            assertEquals("type preserved", "OOLONG", c.getString(1))
            assertEquals("enrichmentState preserved", "DONE", c.getString(2))
            assertEquals("sample createdAt is NULL right after migrate (never backfilled)", true, c.isNull(3))
        }
        db.query("SELECT name, position, createdAtEpochMs FROM boards WHERE id = 'b1'").use { c ->
            assertEquals("the v8 board survives the migration", 1, c.count)
            c.moveToFirst()
            assertEquals("board name preserved", "Любимое", c.getString(0))
            assertEquals("board position preserved", 3, c.getInt(1))
            assertEquals("board createdAt is NULL right after migrate", true, c.isNull(2))
        }
        db.close()
    }

    @Test
    fun v7_enforcesForeignKeys_cascadeAndSetNull() {
        // De-risks the JVM gate (tea-sample-split-v7.md Q8: "Robolectric can mock FK behavior
        // incorrectly"). Proves Robolectric's SQLite enforces the exact FK semantics v7 relies on.
        val db = helper.createDatabase(TEST_DB, 7)
        // MigrationTestHelper opens with foreign_keys OFF (migration mode); turn it on like Room does.
        db.execSQL("PRAGMA foreign_keys = ON")
        db.execSQL("INSERT INTO boards (id, name, position) VALUES ('b1', 'Board', 0)")
        db.execSQL("INSERT INTO catalog_refs (id, type, fetchedAtEpochMs) VALUES (42, 'OOLONG', 0)")
        db.execSQL("INSERT INTO tea_samples (id, type, enrichmentState, catalogTeaId) VALUES ('t1', 'OOLONG', 'NONE', 42)")
        db.execSQL("INSERT INTO placements (id, boardId, teaId, tierId, position) VALUES ('p1', 'b1', 't1', NULL, 0)")

        // SET NULL: evicting the catalog ref must NOT delete the sample — it just unlinks it (P1-1).
        db.execSQL("DELETE FROM catalog_refs WHERE id = 42")
        db.query("SELECT catalogTeaId FROM tea_samples WHERE id = 't1'").use { c ->
            c.moveToFirst()
            assertEquals("sample survives ref eviction", 1, c.count)
            assertEquals("catalogTeaId is set to NULL", true, c.isNull(0))
        }

        // CASCADE: deleting the parent sample removes its placement.
        db.execSQL("DELETE FROM tea_samples WHERE id = 't1'")
        db.query("SELECT COUNT(*) FROM placements").use { c ->
            c.moveToFirst()
            assertEquals("placement cascade-deletes with its sample", 0, c.getInt(0))
        }

        // ENFORCEMENT: an orphan placement (no such sample) must be rejected, not silently accepted.
        try {
            db.execSQL("INSERT INTO placements (id, boardId, teaId, tierId, position) VALUES ('p2', 'b1', 'ghost', NULL, 0)")
            fail("expected a foreign-key constraint violation for the orphan placement")
        } catch (_: SQLiteConstraintException) {
            // expected — Robolectric's SQLite enforces the FK
        }
        db.close()
    }

    private companion object {
        const val TEST_DB = "schema-test.db"
    }
}
