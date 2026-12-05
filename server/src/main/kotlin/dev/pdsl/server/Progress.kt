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
    fun put(userId: String, pubId: String, fileId: String, sha: String?, locator: JsonObject, readAt: Long, deviceId: String): PutResult =
        db.tx {
            val current = query("SELECT * FROM progress WHERE user_id = ? AND publication_id = ?", userId, pubId, map = ::recOf).firstOrNull()
            if (current != null && readAt <= current.readAt) return@tx PutResult.Stale(current)
            val receivedAt = ServerClock.next()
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

    /** Deletes and returns the deletion time (server clock), or null when there was nothing to delete. */
    fun delete(userId: String, pubId: String, deviceId: String): Long? = db.tx {
        val n = update("DELETE FROM progress WHERE user_id = ? AND publication_id = ?", userId, pubId)
        if (n == 0) return@tx null
        val at = ServerClock.next()
        update(
            "INSERT OR REPLACE INTO progress_deletions (user_id, publication_id, device_id, deleted_at) VALUES (?, ?, ?, ?)",
            userId, pubId, deviceId, at,
        )
        at
    }

    /** `GET /progress` (spec 6.5): progress received in (since, until], oldest first. */
    fun list(userId: String, since: Long?, until: Long, req: PageRequest): Page<ProgressRec> = db.tx {
        keysetPage(
            "*", "FROM progress WHERE user_id = ? AND received_at > ? AND received_at <= ?",
            listOf(userId, since ?: Long.MIN_VALUE, until), Keyset(listOf("received_at", "publication_id")), req, map = ::recOf,
        )
    }

    fun deletionsSince(userId: String, since: Long, until: Long): List<ProgressDeletion> = db.tx {
        query(
            "SELECT * FROM progress_deletions WHERE user_id = ? AND deleted_at > ? AND deleted_at <= ? ORDER BY deleted_at, publication_id",
            userId, since, until,
        ) { ProgressDeletion(it.getString("publication_id"), it.getString("device_id"), formatTime(it.getLong("deleted_at"))) }
    }

    fun countForUser(userId: String): Int = db.tx { query("SELECT COUNT(*) FROM progress WHERE user_id = ?", userId) { it.getInt(1) }.first() }
}
