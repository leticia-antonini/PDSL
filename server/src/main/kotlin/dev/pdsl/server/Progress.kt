package dev.pdsl.server

import kotlinx.serialization.json.JsonObject
import java.sql.ResultSet

data class ProgressRec(
    val publicationId: String,
    val fileId: String,
    val fileSha256: String?,
    val locator: JsonObject,
    val readAt: Long,
    val deviceId: String,
    val receivedAt: Long,
) {
    fun dto() = ProgressDto(publicationId, fileId, fileSha256, locator, formatTime(readAt), deviceId, formatTime(receivedAt))
}

sealed interface PutResult {
    data class Saved(val progress: ProgressRec) : PutResult
    data class Stale(val current: ProgressRec) : PutResult
}

class ProgressStore(private val db: Db) {

    private fun recOf(rs: ResultSet) = ProgressRec(
        rs.getString("publication_id"),
        rs.getString("file_id"),
        rs.getString("file_sha256"),
        json.decodeFromString(JsonObject.serializer(), rs.getString("locator_json")),
        rs.getLong("read_at"),
        rs.getString("device_id"),
        rs.getLong("received_at"),
    )

    fun get(userId: String, pubId: String): ProgressRec? =
        db.tx { query("SELECT * FROM progress WHERE user_id = ? AND publication_id = ?", userId, pubId, map = ::recOf).firstOrNull() }

    /**
     * Most recent wins (spec 6.4). [readAt] is already clamped against clock skew by the caller.
     * The comparison and the write happen in one transaction so two devices cannot race.
     */
    fun put(userId: String, pubId: String, fileId: String, sha: String?, locator: JsonObject, readAt: Long, deviceId: String, receivedAt: Long): PutResult =
        db.tx {
            val current = query("SELECT * FROM progress WHERE user_id = ? AND publication_id = ?", userId, pubId, map = ::recOf).firstOrNull()
            if (current != null && readAt <= current.readAt) return@tx PutResult.Stale(current)
            val rec = ProgressRec(pubId, fileId, sha, locator, readAt, deviceId, receivedAt)
            update(
                """INSERT INTO progress (user_id, publication_id, file_id, file_sha256, locator_json, read_at, device_id, received_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(user_id, publication_id) DO UPDATE SET file_id = excluded.file_id, file_sha256 = excluded.file_sha256,
                   locator_json = excluded.locator_json, read_at = excluded.read_at, device_id = excluded.device_id, received_at = excluded.received_at""",
                userId, pubId, fileId, sha, locator.toString(), readAt, deviceId, receivedAt,
            )
            update("DELETE FROM progress_deletions WHERE user_id = ? AND publication_id = ?", userId, pubId)
            PutResult.Saved(rec)
        }

    fun delete(userId: String, pubId: String, deviceId: String): Boolean = db.tx {
        val n = update("DELETE FROM progress WHERE user_id = ? AND publication_id = ?", userId, pubId)
        if (n > 0) {
            update(
                "INSERT OR REPLACE INTO progress_deletions (user_id, publication_id, device_id, deleted_at) VALUES (?, ?, ?, ?)",
                userId, pubId, deviceId, nowMs(),
            )
        }
        n > 0
    }

    /** Progress received after [since] (server clock), oldest first, limit + 1 rows. */
    fun since(userId: String, since: Long?, offset: Int, limit: Int): List<ProgressRec> = db.tx {
        query(
            "SELECT * FROM progress WHERE user_id = ? AND received_at > ? ORDER BY received_at, publication_id LIMIT ? OFFSET ?",
            userId, since ?: Long.MIN_VALUE, limit + 1, offset, map = ::recOf,
        )
    }

    fun deletionsSince(userId: String, since: Long?): List<ProgressDeletion> = db.tx {
        query(
            "SELECT * FROM progress_deletions WHERE user_id = ? AND deleted_at > ? ORDER BY deleted_at",
            userId, since ?: Long.MIN_VALUE,
        ) { ProgressDeletion(it.getString("publication_id"), it.getString("device_id"), formatTime(it.getLong("deleted_at"))) }
    }

    fun countForUser(userId: String): Int = db.tx { query("SELECT COUNT(*) FROM progress WHERE user_id = ?", userId) { it.getInt(1) }.first() }
}
