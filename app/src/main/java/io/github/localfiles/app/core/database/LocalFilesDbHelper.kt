package io.github.localfiles.app.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class LocalFilesDbHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE file_nodes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                media_store_id INTEGER,
                content_uri TEXT NOT NULL UNIQUE,
                rel_path TEXT NOT NULL,
                display_name TEXT NOT NULL,
                mime_type TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                date_modified_sec INTEGER NOT NULL,
                date_taken_ms INTEGER,
                lat_e5 INTEGER,
                lon_e5 INTEGER,
                city_name TEXT,
                blake3_hex TEXT,
                phash64 INTEGER,
                blur_score REAL,
                compression_state INTEGER NOT NULL DEFAULT 0,
                index_flags INTEGER NOT NULL DEFAULT 0,
                vector_slot INTEGER,
                is_vaulted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_file_nodes_mtime ON file_nodes(date_modified_sec DESC)")
        db.execSQL("CREATE INDEX idx_file_nodes_mime ON file_nodes(mime_type)")
        db.execSQL("CREATE INDEX idx_file_nodes_size ON file_nodes(size_bytes DESC)")
        db.execSQL("CREATE INDEX idx_file_nodes_vslot ON file_nodes(vector_slot)")

        // Standalone FTS4 table (100% compatible with stock AOSP/Samsung SQLite across API 26-37)
        createFts4Table(db)

        db.execSQL(
            """
            CREATE TABLE faces (
                face_id INTEGER PRIMARY KEY AUTOINCREMENT,
                file_id INTEGER NOT NULL REFERENCES file_nodes(id) ON DELETE CASCADE,
                bbox_blob BLOB NOT NULL,
                quality_score REAL NOT NULL,
                cluster_id INTEGER,
                vec_slot INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE face_constraints (
                entity_a INTEGER NOT NULL,
                entity_b INTEGER NOT NULL,
                constraint_type INTEGER NOT NULL,
                PRIMARY KEY (entity_a, entity_b)
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE index_checkpoints (
                key TEXT PRIMARY KEY,
                value_text TEXT NOT NULL,
                updated_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("DROP TRIGGER IF EXISTS trg_fts_ai")
            db.execSQL("DROP TRIGGER IF EXISTS trg_fts_ad")
            db.execSQL("DROP TRIGGER IF EXISTS trg_fts_au")
            db.execSQL("DROP TABLE IF EXISTS file_fts")
            db.execSQL("DROP TABLE IF EXISTS file_fts_store")
            createFts4Table(db)
        }
    }

    private fun createFts4Table(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS file_fts USING fts4(
                display_name,
                rel_path,
                city_name,
                ocr_text,
                doc_text,
                person_tags,
                tokenize=unicode61
            )
            """.trimIndent()
        )
    }

    companion object {
        const val DB_NAME = "localfiles_catalog.db"
        const val DB_VERSION = 2
    }
}
