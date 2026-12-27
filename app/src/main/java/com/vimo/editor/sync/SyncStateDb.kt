package com.vimo.editor.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class SyncedFileRecord(
    val workspaceId: String,
    val relativePath: String,
    val contentHash: String,
    val remoteRev: String?,
    val localMtime: Long
)

class SyncStateDb(context: Context) : SQLiteOpenHelper(context, "vimo_sync.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE workspace_cursor (
                workspace_id TEXT PRIMARY KEY,
                cursor TEXT NOT NULL,
                last_sync_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE synced_files (
                workspace_id TEXT NOT NULL,
                relative_path TEXT NOT NULL,
                content_hash TEXT NOT NULL,
                remote_rev TEXT,
                local_mtime INTEGER NOT NULL,
                PRIMARY KEY (workspace_id, relative_path)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun getCursor(workspaceId: String): String? {
        readableDatabase.rawQuery(
            "SELECT cursor FROM workspace_cursor WHERE workspace_id = ?",
            arrayOf(workspaceId)
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setCursor(workspaceId: String, cursor: String) {
        val cv = ContentValues().apply {
            put("workspace_id", workspaceId)
            put("cursor", cursor)
            put("last_sync_ms", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("workspace_cursor", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getAllRecords(workspaceId: String): Map<String, SyncedFileRecord> {
        val map = mutableMapOf<String, SyncedFileRecord>()
        readableDatabase.rawQuery(
            "SELECT relative_path, content_hash, remote_rev, local_mtime FROM synced_files WHERE workspace_id = ?",
            arrayOf(workspaceId)
        ).use { c ->
            while (c.moveToNext()) {
                val rel = c.getString(0)
                map[rel] = SyncedFileRecord(
                    workspaceId = workspaceId,
                    relativePath = rel,
                    contentHash = c.getString(1),
                    remoteRev = if (c.isNull(2)) null else c.getString(2),
                    localMtime = c.getLong(3)
                )
            }
        }
        return map
    }

    fun upsertRecord(record: SyncedFileRecord) {
        val cv = ContentValues().apply {
            put("workspace_id", record.workspaceId)
            put("relative_path", record.relativePath)
            put("content_hash", record.contentHash)
            put("remote_rev", record.remoteRev)
            put("local_mtime", record.localMtime)
        }
        writableDatabase.insertWithOnConflict("synced_files", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteRecord(workspaceId: String, relativePath: String) {
        writableDatabase.delete(
            "synced_files",
            "workspace_id = ? AND relative_path = ?",
            arrayOf(workspaceId, relativePath)
        )
    }

    fun clearWorkspace(workspaceId: String) {
        writableDatabase.delete("workspace_cursor", "workspace_id = ?", arrayOf(workspaceId))
        writableDatabase.delete("synced_files", "workspace_id = ?", arrayOf(workspaceId))
    }
}
