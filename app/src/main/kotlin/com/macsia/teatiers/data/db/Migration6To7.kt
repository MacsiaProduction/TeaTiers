package com.macsia.teatiers.data.db

import androidx.room.migration.Migration

// Keep v6 ids and rebuild the four child foreign keys before dropping their old parent.
val MIGRATION_6_7 = Migration(6, 7) { db ->
    db.execSQL(
        """
            CREATE TABLE catalog_refs (id INTEGER NOT NULL, type TEXT NOT NULL, wikidataQid TEXT, originCountry TEXT,
            region TEXT, cultivar TEXT, oxidationMin INTEGER, oxidationMax INTEGER, brand TEXT, verificationStatus
            TEXT, confidence REAL, enrichmentState TEXT, shortBlurb TEXT, source TEXT, sourceUrl TEXT, license TEXT,
            fetchedAtEpochMs INTEGER NOT NULL, PRIMARY KEY(id))
        """.trimIndent(),
    )
    db.execSQL(
        """
            INSERT INTO catalog_refs(id,type,fetchedAtEpochMs) SELECT catalogTeaId,type,0 FROM teas WHERE
            catalogTeaId IS NOT NULL
        """.trimIndent(),
    )
    db.execSQL(
        """
            CREATE TABLE tea_samples (id TEXT NOT NULL, nameRu TEXT, nameZh TEXT, pinyin TEXT, nameEn TEXT, type TEXT
            NOT NULL, origin TEXT, shortBlurb TEXT, notes TEXT, catalogTeaId INTEGER, enrichmentState TEXT NOT NULL,
            vendor TEXT, product TEXT, harvestYear INTEGER, batch TEXT, grade TEXT, displayNamePref TEXT, PRIMARY
            KEY(id), FOREIGN KEY(catalogTeaId) REFERENCES catalog_refs(id) ON UPDATE NO ACTION ON DELETE SET NULL )
        """.trimIndent(),
    )
    db.execSQL(
        """
            INSERT INTO
            tea_samples(id,nameRu,nameZh,pinyin,nameEn,type,origin,shortBlurb,notes,catalogTeaId,enrichmentState)
            SELECT id,nameRu,nameZh,pinyin,nameEn,type,origin,shortBlurb,notes,catalogTeaId,enrichmentState FROM teas
        """.trimIndent(),
    )
    db.execSQL("CREATE INDEX index_tea_samples_catalogTeaId ON tea_samples (catalogTeaId)")
    db.execSQL("ALTER TABLE placements RENAME TO old_placements")
    db.execSQL(
        """
            CREATE TABLE placements (id TEXT NOT NULL, boardId TEXT NOT NULL, teaId TEXT NOT NULL, tierId TEXT,
            position INTEGER NOT NULL, PRIMARY KEY(id), FOREIGN KEY(boardId) REFERENCES boards(id) ON UPDATE NO
            ACTION ON DELETE CASCADE , FOREIGN KEY(teaId) REFERENCES tea_samples(id) ON UPDATE NO ACTION ON DELETE
            CASCADE )
        """.trimIndent(),
    )
    db.execSQL("INSERT INTO placements SELECT * FROM old_placements")
    db.execSQL("DROP TABLE old_placements")
    db.execSQL("CREATE UNIQUE INDEX index_placements_boardId_teaId ON placements (boardId, teaId)")
    db.execSQL("CREATE INDEX index_placements_teaId ON placements (teaId)")
    db.execSQL("CREATE INDEX index_placements_tierId ON placements (tierId)")
    db.execSQL("ALTER TABLE tea_flavors RENAME TO old_tea_flavors")
    db.execSQL(
        """
            CREATE TABLE tea_flavors (teaId TEXT NOT NULL, dimension TEXT NOT NULL, intensity INTEGER NOT NULL,
            position INTEGER NOT NULL, PRIMARY KEY(teaId, dimension), FOREIGN KEY(teaId) REFERENCES tea_samples(id)
            ON UPDATE NO ACTION ON DELETE CASCADE )
        """.trimIndent(),
    )
    db.execSQL("INSERT INTO tea_flavors SELECT * FROM old_tea_flavors")
    db.execSQL("DROP TABLE old_tea_flavors")
    db.execSQL("ALTER TABLE purchase_locations RENAME TO old_purchase_locations")
    db.execSQL(
        """
            CREATE TABLE purchase_locations (id TEXT NOT NULL, teaId TEXT NOT NULL, position INTEGER NOT NULL, kind
            TEXT NOT NULL, label TEXT, value TEXT NOT NULL, PRIMARY KEY(id), FOREIGN KEY(teaId) REFERENCES
            tea_samples(id) ON UPDATE NO ACTION ON DELETE CASCADE )
        """.trimIndent(),
    )
    db.execSQL("INSERT INTO purchase_locations SELECT * FROM old_purchase_locations")
    db.execSQL("DROP TABLE old_purchase_locations")
    db.execSQL("CREATE INDEX index_purchase_locations_teaId ON purchase_locations (teaId)")
    db.execSQL("ALTER TABLE tea_photos RENAME TO old_tea_photos")
    db.execSQL(
        """
            CREATE TABLE tea_photos (id TEXT NOT NULL, teaId TEXT NOT NULL, uri TEXT NOT NULL, position INTEGER NOT
            NULL, source TEXT NOT NULL, license TEXT, sourceUrl TEXT, createdAtEpochMs INTEGER NOT NULL, PRIMARY
            KEY(id), FOREIGN KEY(teaId) REFERENCES tea_samples(id) ON UPDATE NO ACTION ON DELETE CASCADE )
        """.trimIndent(),
    )
    db.execSQL("INSERT INTO tea_photos SELECT * FROM old_tea_photos")
    db.execSQL("DROP TABLE old_tea_photos")
    db.execSQL("CREATE INDEX index_tea_photos_teaId ON tea_photos (teaId)")
    db.execSQL("DROP TABLE teas")
    db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }
}
