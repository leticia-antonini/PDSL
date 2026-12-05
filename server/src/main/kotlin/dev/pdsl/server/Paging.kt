package dev.pdsl.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.ResultSet
import java.util.Base64

/**
 * Keyset pagination (spec 4.2). A list is defined by SQL sort keys that all go in the same direction and end with a
 * unique column, so the order is total. The cursor carries the keys of the last item returned plus a hash of the
 * request's filters, so a cursor from another query is rejected as invalid.
 */
data class Keyset(val keys: List<String>, val desc: Boolean = false)

data class PageRequest(val size: Int, val after: List<Any>?, val queryHash: String)

data class Page<T>(val items: List<T>, val nextKeys: List<Any>?, val total: Int?)

class InvalidCursor : RuntimeException()

object Cursors {
    const val DEFAULT_SIZE = 50
    const val MAX_SIZE = 100

    fun encode(keys: List<Any>, queryHash: String): String {
        val obj = buildJsonObject {
            put("k", JsonArray(keys.map { k ->
                when (k) {
                    is Number -> JsonPrimitive(k)
                    else -> JsonPrimitive(k.toString())
                }
            }))
            put("h", queryHash)
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(obj.toString().toByteArray())
    }

    fun decode(cursor: String, queryHash: String, keyCount: Int? = null): List<Any> {
        val obj = try {
            json.parseToJsonElement(String(Base64.getUrlDecoder().decode(cursor))).jsonObject
        } catch (_: Exception) {
            throw InvalidCursor()
        }
        if (obj["h"]?.jsonPrimitive?.content != queryHash) throw InvalidCursor()
        val keys = (obj["k"] as? JsonArray ?: throw InvalidCursor()).map { el ->
            val p = el as? JsonPrimitive ?: throw InvalidCursor()
            when {
                p.isString -> p.content
                p.longOrNull != null -> p.longOrNull!!
                else -> p.content.toDoubleOrNull() ?: throw InvalidCursor()
            }
        }
        if (keyCount != null && keys.size != keyCount) throw InvalidCursor()
        return keys
    }
}

/**
 * Runs one page of a keyset query. [select] is the column list, [from] the FROM/JOIN/WHERE part (it may use `?`
 * placeholders bound from [args]).
 */
fun <T> Connection.keysetPage(
    select: String,
    from: String,
    args: List<Any?>,
    order: Keyset,
    req: PageRequest,
    withTotal: Boolean = true,
    map: (ResultSet) -> T,
): Page<T> {
    val n = order.keys.size
    if (req.after != null && req.after.size != n) throw InvalidCursor()
    val keyCols = order.keys.mapIndexed { i, k -> "$k AS _k$i" }.joinToString(", ")
    val dir = if (order.desc) "DESC" else "ASC"
    val cmp = if (order.desc) "<" else ">"
    val names = (0 until n).joinToString(", ") { "_k$it" }
    val where = if (req.after != null) "WHERE ($names) $cmp (${(0 until n).joinToString(", ") { "?" }})" else ""
    val sql = "SELECT * FROM (SELECT $select, $keyCols $from) $where ORDER BY ${(0 until n).joinToString(", ") { "_k$it $dir" }} LIMIT ?"
    val allArgs = args + (req.after ?: emptyList()) + (req.size + 1)
    val rows = ArrayList<Pair<T, List<Any>>>()
    prepareStatement(sql).use { st ->
        bind(st, allArgs.toTypedArray())
        st.executeQuery().use { rs ->
            while (rs.next()) {
                val keys = (0 until n).map { i ->
                    when (val v = rs.getObject("_k$i")) {
                        null -> ""
                        is Int -> v.toLong()
                        is Long, is Double, is String -> v
                        is Float -> v.toDouble()
                        is Boolean -> if (v) 1L else 0L
                        else -> v.toString()
                    }
                }
                rows += map(rs) to keys
            }
        }
    }
    val total = if (withTotal) query("SELECT COUNT(*) $from", *args.toTypedArray()) { it.getInt(1) }.first() else null
    val page = rows.take(req.size)
    val next = if (rows.size > req.size) page.last().second else null
    return Page(page.map { it.first }, next, total)
}
