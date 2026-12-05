package dev.pdsl.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import java.sql.ResultSet

/** Bookmarks, highlights and notes (spec 7). */
class AnnotationStore(private val db: Db) {

    data class Rec(
        val id: String,
        val publicationId: String,
        val body: JsonObject,
        val deleted: Boolean,
        val updatedAt: Long,
        val deviceId: String,
        val receivedAt: Long,
    ) {
        /** Stored object plus the server fields (spec 7.2). */
        fun dto(): JsonObject = JsonObject(body + mapOf("deviceId" to JsonPrimitive(deviceId), "receivedAt" to JsonPrimitive(formatTime(receivedAt))))
    }

    sealed interface PutResult {
        data class Created(val rec: Rec) : PutResult
        data class Updated(val rec: Rec) : PutResult
        data class Unchanged(val rec: Rec) : PutResult
        data class Stale(val current: Rec) : PutResult
    }

    private fun recOf(rs: ResultSet) = Rec(
        rs.getString("id"),
        rs.getString("publication_id"),
        json.parseToJsonElement(rs.getString("body_json")).jsonObject,
        rs.getInt("deleted") == 1,
        rs.getLong("updated_at"),
        rs.getString("device_id"),
        rs.getLong("received_at"),
    )

    fun get(userId: String, id: String): Rec? =
        db.tx { query("SELECT * FROM annotations WHERE user_id = ? AND id = ?", userId, id, map = ::recOf).firstOrNull() }

    /**
     * Steps 4 to 7 of spec 7.3. [body] is already validated and normalized (server fields removed, `deleted` explicit,
     * `updatedAt` clamped); [updatedAt] is its value in ms.
     */
    fun put(userId: String, id: String, body: JsonObject, updatedAt: Long, deviceId: String): PutResult = db.tx {
        val current = query("SELECT * FROM annotations WHERE user_id = ? AND id = ?", userId, id, map = ::recOf).firstOrNull()
        if (current != null) {
            if (updatedAt == current.updatedAt && body == current.body) return@tx PutResult.Unchanged(current)
            if (updatedAt <= current.updatedAt) return@tx PutResult.Stale(current)
        }
        val now = ServerClock.next()
        val deleted = body["deleted"] == JsonPrimitive(true)
        val progression = ((body["locator"] as? JsonObject)?.get("progression") as? JsonPrimitive)?.doubleOrNull ?: 0.0
        val rec = Rec(id, (body["publicationId"] as JsonPrimitive).content, body, deleted, updatedAt, deviceId, now)
        update(
            """INSERT INTO annotations (user_id, id, publication_id, body_json, deleted, progression, created_at, updated_at, device_id, received_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT(user_id, id) DO UPDATE SET body_json = excluded.body_json, deleted = excluded.deleted, progression = excluded.progression,
               created_at = excluded.created_at, updated_at = excluded.updated_at, device_id = excluded.device_id, received_at = excluded.received_at""",
            userId, id, rec.publicationId, body.toString(), deleted, progression,
            (body["createdAt"] as JsonPrimitive).content, updatedAt, deviceId, now,
        )
        if (current == null) PutResult.Created(rec) else PutResult.Updated(rec)
    }

    /** `GET /annotations` (spec 7.5). */
    fun list(userId: String, publicationId: String?, since: Long?, until: Long, req: PageRequest): Page<Rec> = db.tx {
        val where = mutableListOf("user_id = ?")
        val args = mutableListOf<Any?>(userId)
        publicationId?.let { where += "publication_id = ?"; args += it }
        val order = if (publicationId != null && since == null) {
            where += "deleted = 0"
            Keyset(listOf("progression", "created_at", "id"))
        } else {
            if (since == null) where += "deleted = 0" else { where += "received_at > ?"; args += since }
            where += "received_at <= ?"; args += until
            Keyset(listOf("received_at", "id"))
        }
        keysetPage("*", "FROM annotations WHERE " + where.joinToString(" AND "), args, order, req, map = ::recOf)
    }

    companion object {
        val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val KINDS = setOf("bookmark", "highlight", "note")
        const val NOTE_LIMIT = 10_000
        const val TEXT_LIMIT = 4_000
        const val CONTEXT_LIMIT = 64
        private val SERVER_FIELDS = setOf("deviceId", "receivedAt")

        /**
         * Validates a PUT body (spec 7.3 step 1) and returns it normalized: server fields removed, `id` set, `deleted`
         * explicit, tombstones reduced to the fields they need. [fileOk] tells whether a fileId belongs to the
         * publication (null when the publication no longer exists).
         */
        fun normalize(id: String, raw: JsonObject, fileOk: ((String) -> Boolean)?): JsonObject {
            if (!id.matches(UUID)) throw badRequest("O id da anotação deve ser um UUID em minúsculas.")
            (raw["id"] as? JsonPrimitive)?.let { if (it.content != id) throw badRequest("O id do corpo é diferente do id do caminho.") }
            fun str(key: String) = (raw[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val publicationId = str("publicationId") ?: throw badRequest("Campo publicationId obrigatório.")
            val kind = str("kind") ?: throw badRequest("Campo kind obrigatório.")
            if (kind !in KINDS) throw badRequest("kind deve ser bookmark, highlight ou note.")
            val createdAt = str("createdAt")?.takeIf { parseTime(it) != null } ?: throw badRequest("createdAt obrigatório (RFC 3339).")
            str("updatedAt")?.takeIf { parseTime(it) != null } ?: throw badRequest("updatedAt obrigatório (RFC 3339).")
            val deletedEl = raw["deleted"]
            val deleted = when {
                deletedEl == null || deletedEl is JsonNull -> false
                deletedEl is JsonPrimitive && deletedEl.booleanOrNull != null -> deletedEl.booleanOrNull!!
                else -> throw badRequest("deleted deve ser true ou false.")
            }
            if (deleted) {
                return JsonObject(
                    mapOf(
                        "id" to JsonPrimitive(id), "publicationId" to JsonPrimitive(publicationId), "kind" to JsonPrimitive(kind),
                        "createdAt" to JsonPrimitive(createdAt), "updatedAt" to raw["updatedAt"]!!, "deleted" to JsonPrimitive(true),
                    ),
                )
            }
            val fileId = str("fileId") ?: throw badRequest("Campo fileId obrigatório.")
            if (fileOk != null && !fileOk(fileId)) throw badRequest("fileId não pertence a esta publicação.")
            val locator = raw["locator"] as? JsonObject ?: throw badRequest("Campo locator obrigatório.")
            validateLocator(locator)
            val type = (locator["type"] as JsonPrimitive).content
            val note = raw["note"]?.takeIf { it !is JsonNull }?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw badRequest("note deve ser texto.") }
            if (note != null && note.length > NOTE_LIMIT) throw badRequest("note passa de $NOTE_LIMIT caracteres.")
            checkText(locator, "locator")
            for (key in listOf("color", "style")) {
                raw[key]?.takeIf { it !is JsonNull }?.let { v ->
                    if (v !is JsonPrimitive || !v.isString || v.content.length > 32) throw badRequest("$key inválido.")
                }
            }
            when (kind) {
                "note" -> if (note.isNullOrBlank()) throw badRequest("Uma nota precisa de note não vazio.")
                "highlight" -> if (type == "epub") {
                    val end = raw["end"] as? JsonObject ?: throw badRequest("Destaque em EPUB precisa de end.")
                    validateLocator(end)
                    if ((end["type"] as JsonPrimitive).content != "epub") throw badRequest("end deve ser um localizador epub.")
                    if (end["href"] != locator["href"]) throw badRequest("locator e end devem ter o mesmo href (um destaque não atravessa capítulos).")
                    checkText(end, "end")
                    val hl = ((locator["text"] as? JsonObject)?.get("highlight") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (hl.isNullOrEmpty()) throw badRequest("Destaque em EPUB precisa de locator.text.highlight.")
                } else {
                    val rects = raw["rects"] as? JsonArray ?: throw badRequest("Destaque em página precisa de rects.")
                    if (rects.isEmpty()) throw badRequest("rects precisa de pelo menos uma região.")
                    rects.forEach { r -> checkRect(r) }
                }
            }
            val clean = raw.filterKeys { it !in SERVER_FIELDS }.toMutableMap()
            clean["id"] = JsonPrimitive(id)
            clean["deleted"] = JsonPrimitive(false)
            return JsonObject(clean)
        }

        private fun checkText(loc: JsonObject, name: String) {
            val text = loc["text"] ?: return
            if (text is JsonNull) return
            val obj = text as? JsonObject ?: throw badRequest("$name.text deve ser um objeto.")
            for ((k, limit) in listOf("highlight" to TEXT_LIMIT, "before" to CONTEXT_LIMIT * 4, "after" to CONTEXT_LIMIT * 4)) {
                val v = obj[k] ?: continue
                if (v is JsonNull) continue
                val s = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw badRequest("$name.text.$k deve ser texto.")
                if (s.length > limit) throw badRequest("$name.text.$k passa de $limit caracteres.")
            }
        }

        private fun checkRect(r: JsonElement) {
            val o = r as? JsonObject ?: throw badRequest("Cada região de rects deve ser {x, y, w, h}.")
            fun n(k: String) = (o[k] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull ?: throw badRequest("rects.$k obrigatório.")
            val x = n("x"); val y = n("y"); val w = n("w"); val h = n("h")
            val eps = 1e-9
            if (listOf(x, y, w, h).any { it < 0 || it > 1 } || x + w > 1 + eps || y + h > 1 + eps) {
                throw badRequest("Regiões de rects devem ficar entre 0 e 1 (x + w e y + h até 1).")
            }
        }
    }
}
