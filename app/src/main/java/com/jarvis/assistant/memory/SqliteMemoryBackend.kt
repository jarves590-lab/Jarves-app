package com.jarvis.assistant.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.jarvis.assistant.data.JarvisPreferences
import java.io.File

/**
 * Android SQLite storage backend stored inside `context.noBackupFilesDir` (excluded from
 * system/cloud backups). Every stored memory content column is AES-256-GCM ciphertext and
 * every index token is an HMAC-SHA256 blinded hash so zero plaintext exists in the `.db` file.
 */
class SqliteMemoryBackend(context: Context) :
    SQLiteOpenHelper(
        context.applicationContext,
        File(context.applicationContext.noBackupFilesDir ?: context.applicationContext.filesDir, DB_NAME).absolutePath,
        null,
        DB_VERSION
    ),
    MemoryStorageBackend {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_records (
                id TEXT PRIMARY KEY,
                layer TEXT NOT NULL,
                category TEXT NOT NULL,
                content_cipher TEXT NOT NULL,
                subject_hash TEXT NOT NULL,
                token_hashes TEXT NOT NULL,
                source TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                last_used_at INTEGER NOT NULL,
                importance REAL NOT NULL,
                confidence REAL NOT NULL,
                use_count INTEGER NOT NULL,
                sensitivity_tag TEXT NOT NULL,
                expires_at INTEGER,
                supersedes_id TEXT,
                user_pinned INTEGER NOT NULL,
                active INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memory_active_layer ON memory_records(active, layer)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memory_subject ON memory_records(subject_hash)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS working_checkpoint (
                slot INTEGER PRIMARY KEY,
                cipher TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    override fun loadAllRows(): List<StoredMemoryRow> {
        val out = ArrayList<StoredMemoryRow>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT id, layer, category, content_cipher, subject_hash, token_hashes, source, " +
                "created_at, updated_at, last_used_at, importance, confidence, use_count, " +
                "sensitivity_tag, expires_at, supersedes_id, user_pinned, active FROM memory_records",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    StoredMemoryRow(
                        id = c.getString(0),
                        layer = c.getString(1),
                        category = c.getString(2),
                        contentCiphertext = c.getString(3),
                        subjectHash = c.getString(4),
                        tokenHashesCsv = c.getString(5),
                        source = c.getString(6),
                        createdAtMs = c.getLong(7),
                        updatedAtMs = c.getLong(8),
                        lastUsedAtMs = c.getLong(9),
                        importance = c.getFloat(10),
                        confidence = c.getFloat(11),
                        useCount = c.getInt(12),
                        sensitivityTag = c.getString(13),
                        expiresAtMs = if (c.isNull(14)) null else c.getLong(14),
                        supersedesId = if (c.isNull(15)) null else c.getString(15),
                        userPinned = c.getInt(16) != 0,
                        active = c.getInt(17) != 0
                    )
                )
            }
        }
        return out
    }

    override fun upsertRow(row: StoredMemoryRow) {
        val cv = ContentValues().apply {
            put("id", row.id)
            put("layer", row.layer)
            put("category", row.category)
            put("content_cipher", row.contentCiphertext)
            put("subject_hash", row.subjectHash)
            put("token_hashes", row.tokenHashesCsv)
            put("source", row.source)
            put("created_at", row.createdAtMs)
            put("updated_at", row.updatedAtMs)
            put("last_used_at", row.lastUsedAtMs)
            put("importance", row.importance)
            put("confidence", row.confidence)
            put("use_count", row.useCount)
            put("sensitivity_tag", row.sensitivityTag)
            if (row.expiresAtMs != null) put("expires_at", row.expiresAtMs) else putNull("expires_at")
            if (row.supersedesId != null) put("supersedes_id", row.supersedesId) else putNull("supersedes_id")
            put("user_pinned", if (row.userPinned) 1 else 0)
            put("active", if (row.active) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("memory_records", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun deleteRowsByIds(ids: Set<String>): Int {
        if (ids.isEmpty()) return 0
        val db = writableDatabase
        var total = 0
        for (id in ids) {
            total += db.delete("memory_records", "id = ?", arrayOf(id))
        }
        return total
    }

    override fun deleteAllRows(): Int {
        val db = writableDatabase
        db.delete("working_checkpoint", null, null)
        return db.delete("memory_records", null, null)
    }

    override fun saveWorkingCheckpoint(ciphertext: String) {
        val db = writableDatabase
        if (ciphertext.isBlank()) {
            db.delete("working_checkpoint", "slot = 1", null)
            return
        }
        val cv = ContentValues().apply {
            put("slot", 1)
            put("cipher", ciphertext)
        }
        db.insertWithOnConflict("working_checkpoint", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun loadWorkingCheckpoint(): String? {
        readableDatabase.rawQuery("SELECT cipher FROM working_checkpoint WHERE slot = 1", null).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    companion object {
        private const val DB_NAME = "jarvis_memory_vault.db"
        private const val DB_VERSION = 1

        @Volatile
        private var singletonVault: MemoryVault? = null

        fun getVault(context: Context, prefs: JarvisPreferences): MemoryVault {
            return singletonVault ?: synchronized(this) {
                singletonVault ?: MemoryVault(
                    backend = SqliteMemoryBackend(context.applicationContext),
                    cipher = MemoryCipher.fromAndroidKeystore(context.applicationContext),
                    isEnabledProvider = { prefs.isMemoryV2Enabled() },
                    isIncognitoProvider = { prefs.isMemoryIncognito() }
                ).also { singletonVault = it }
            }
        }
    }
}
