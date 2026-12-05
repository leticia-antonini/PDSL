package dev.pdsl.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory
import java.sql.ResultSet

/**
 * Catalog change log (spec 4.11) and history retention (spec 4.2.1).
 *
 * Changes to the same publication within 60 seconds are merged while nobody has seen them yet. A change is delivered
 * on the WebSocket after 5 quiet seconds (or 60 seconds after it started), and as soon as someone reads it through
 * `GET /catalog/changes` it is sealed: later edits start a new change.
 */
class CatalogChanges(private val db: Db, private val library: Library, private val events: EventHub) : CatalogListener {
    private val log = LoggerFactory.getLogger(CatalogChanges::class.java)
    private val fieldsSer = ListSerializer(String.serializer())
    private val partsSer = ListSerializer(NewPart.serializer())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun added(pubId: String) = record(pubId, "publication.added", emptySet(), emptyList())
    override fun updated(pubId: String, fields: Set<String>, newParts: List<NewPart>) = record(pubId, "publication.updated", fields, newParts)
    override fun removed(pubId: String) = record(pubId, "publication.removed", emptySet(), emptyList())

    private fun record(pubId: String, type: String, fields: Set<String>, newParts: List<NewPart>) {
        val snapshot = if (type == "publication.removed") null else library.get(pubId)?.let {
            json.encodeToString(PublicationDto.serializer(), it.dto(full = false))
        }
        db.tx {
            val now = ServerClock.next()
            val pending = if (type == "publication.removed") null else query(
                "SELECT * FROM catalog_changes WHERE publication_id = ? AND sealed = 0 AND sent = 0 AND type <> 'publication.removed' AND first_at >= ? ORDER BY seq DESC LIMIT 1",
                pubId, now - MERGE_WINDOW_MS,
            ) { it.toChange() }.firstOrNull()
            if (pending != null) {
                val mergedFields = if (pending.type == "publication.added") emptyList() else (pending.fields.orEmpty() + fields).distinct()
                val mergedParts = if (pending.type == "publication.added") emptyList() else (pending.newParts.orEmpty() + newParts).distinctBy { it.fileId }
                update(
                    "UPDATE catalog_changes SET at = ?, publication_json = COALESCE(?, publication_json), fields_json = ?, new_parts_json = ? WHERE id = ?",
                    now, snapshot, json.encodeToString(fieldsSer, mergedFields), json.encodeToString(partsSer, mergedParts), pending.id,
                )
            } else {
                val seq = query("SELECT COALESCE(MAX(seq), 0) + 1 FROM catalog_changes") { it.getLong(1) }.first()
                update(
                    """INSERT INTO catalog_changes (id, at, first_at, type, publication_id, publication_json, fields_json, new_parts_json)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                    "chg_%08d".format(seq), now, now, type, pubId, snapshot,
                    json.encodeToString(fieldsSer, if (type == "publication.updated") fields.toList() else emptyList()),
                    json.encodeToString(partsSer, if (type == "publication.updated") newParts else emptyList()),
                )
            }
        }
    }

    private data class Row(
        val seq: Long, val id: String, val at: Long, val type: String, val publicationId: String,
        val publicationJson: String?, val fields: List<String>?, val newParts: List<NewPart>?,
    ) {
        fun dto() = ChangeDto(
            id = id,
            at = formatTime(at),
            type = type,
            publication = publicationJson?.let { json.decodeFromString(PublicationDto.serializer(), it) },
            fields = if (type == "publication.updated") fields.orEmpty() else null,
            newParts = if (type == "publication.updated") newParts.orEmpty() else null,
            publicationId = if (type == "publication.removed") publicationId else null,
        )
    }

    private fun ResultSet.toChange() = Row(
        getLong("seq"), getString("id"), getLong("at"), getString("type"), getString("publication_id"), getString("publication_json"),
        json.decodeFromString(fieldsSer, getString("fields_json")), json.decodeFromString(partsSer, getString("new_parts_json")),
    )

    /** `GET /catalog/changes`. Without [since], only `until` (spec 4.11). */
    fun list(since: Long?, until: Long, req: PageRequest): Page<ChangeDto> {
        if (since == null) return Page(emptyList(), null, 0)
        return db.tx {
            val page = keysetPage(
                "c.*", "FROM catalog_changes c WHERE c.at > ? AND c.at <= ?", listOf(since, until),
                Keyset(listOf("c.at", "c.seq")), req,
            ) { it.toChange() }
            if (page.items.isNotEmpty()) {
                // Whoever has seen a change must not see it change under the same id.
                update("UPDATE catalog_changes SET sealed = 1 WHERE seq IN (${page.items.joinToString(",") { "?" }})", *page.items.map { it.seq }.toTypedArray())
            }
            Page(page.items.map { it.dto() }, page.nextKeys, page.total)
        }
    }

    /** Sends ready changes to WebSocket clients with the `catalog` topic. */
    fun flush(force: Boolean = false) {
        val now = if (force) Long.MAX_VALUE / 2 else System.currentTimeMillis()
        val ready = db.tx {
            val rows = query(
                "SELECT * FROM catalog_changes WHERE sent = 0 AND (sealed = 1 OR at <= ? OR first_at <= ?) ORDER BY at, seq",
                now - QUIET_MS, now - MERGE_WINDOW_MS,
            ) { it.toChange() }
            rows.forEach { update("UPDATE catalog_changes SET sent = 1, sealed = 1 WHERE seq = ?", it.seq) }
            rows
        }
        ready.forEach { events.catalogChange(it.dto()) }
    }

    /** Oldest `since` still answerable; older ones get 410 (spec 4.2.1). */
    fun horizon(): Long = db.tx { query("SELECT value FROM settings WHERE key = 'history_horizon'") { it.getString(1).toLong() }.firstOrNull() } ?: 0L

    fun purge(now: Long = System.currentTimeMillis()) {
        val cutoff = now - RETENTION_MS
        db.tx {
            val n = update("DELETE FROM catalog_changes WHERE at < ?", cutoff) +
                update("DELETE FROM progress_deletions WHERE deleted_at < ?", cutoff) +
                update("DELETE FROM annotations WHERE deleted = 1 AND received_at < ?", cutoff)
            // Only a real loss of history moves the horizon: until then any `since` can still be answered.
            if (n > 0) {
                update("INSERT INTO settings (key, value) VALUES ('history_horizon', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", cutoff.toString())
                log.info("Histórico: {} registros com mais de 180 dias descartados.", n)
            }
        }
    }

    fun start() {
        scope.launch {
            var lastPurge = 0L
            while (isActive) {
                runCatching { flush() }.onFailure { log.warn("Falha ao entregar eventos de catálogo", it) }
                if (System.currentTimeMillis() - lastPurge > 3_600_000) {
                    runCatching { purge() }.onFailure { log.warn("Falha ao limpar histórico", it) }
                    lastPurge = System.currentTimeMillis()
                }
                delay(1000)
            }
        }
    }

    companion object {
        const val MERGE_WINDOW_MS = 60_000L
        const val QUIET_MS = 5_000L
        const val RETENTION_MS = 180L * 24 * 3600 * 1000
    }
}
