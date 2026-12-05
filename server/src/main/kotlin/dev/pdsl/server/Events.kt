package dev.pdsl.server

import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** Real-time events (spec 8). Keeps the open WebSocket connections with their active topics. */
class EventHub {
    class Conn(val userId: String, val deviceId: String, val session: WebSocketSession) {
        @Volatile
        var topics: Set<String> = DEFAULT_TOPICS
    }

    private val conns = ConcurrentHashMap.newKeySet<Conn>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun register(userId: String, deviceId: String, session: WebSocketSession): Conn = Conn(userId, deviceId, session).also { conns += it }

    fun unregister(conn: Conn) {
        conns.remove(conn)
    }

    fun connectionCount() = conns.size

    private fun send(targets: List<Conn>, message: JsonObject) {
        val text = message.toString()
        targets.forEach { c -> scope.launch { runCatching { c.session.send(Frame.Text(text)) } } }
    }

    /** Sends to the user's connections with [topic] active, except the device that caused the change (spec 8.5). */
    private fun publish(userId: String, exceptDevice: String, topic: String, message: JsonObject) =
        send(conns.filter { it.userId == userId && it.deviceId != exceptDevice && topic in it.topics }, message)

    fun progressUpdated(userId: String, progress: ProgressRec) = publish(
        userId, progress.deviceId, "progress",
        buildJsonObject {
            put("type", "progress.updated")
            put("progress", json.encodeToJsonElement(ProgressDto.serializer(), progress.dto()))
        },
    )

    fun progressDeleted(userId: String, publicationId: String, deviceId: String, deletedAt: Long) = publish(
        userId, deviceId, "progress",
        buildJsonObject {
            put("type", "progress.deleted")
            put("publicationId", publicationId)
            put("deviceId", deviceId)
            put("deletedAt", formatTime(deletedAt))
        },
    )

    fun annotationUpdated(userId: String, rec: AnnotationStore.Rec) = publish(
        userId, rec.deviceId, "annotations",
        buildJsonObject {
            put("type", "annotation.updated")
            put("annotation", rec.dto())
        },
    )

    /** Catalog events go to every connection with the `catalog` topic, of any user (spec 8.5). */
    fun catalogChange(change: ChangeDto) =
        send(conns.filter { "catalog" in it.topics }, jsonOmitNulls.encodeToJsonElement(ChangeDto.serializer(), change).jsonObject)

    /** Closes connections of revoked devices with 4401 (spec 8.2). */
    fun closeDevice(deviceId: String) = closeWhere { it.deviceId == deviceId }

    fun closeUser(userId: String) = closeWhere { it.userId == userId }

    private fun closeWhere(pred: (Conn) -> Boolean) {
        conns.filter(pred).forEach { c ->
            conns.remove(c)
            scope.launch { runCatching { c.session.close(CloseReason(UNAUTHORIZED, "token revogado")) } }
        }
    }

    companion object {
        const val UNAUTHORIZED: Short = 4401
        val ALL_TOPICS = listOf("progress", "annotations", "catalog")
        val DEFAULT_TOPICS = setOf("progress", "annotations")

        fun readyMessage(conn: Conn) = buildJsonObject {
            put("type", "ready")
            put("deviceId", conn.deviceId)
            put("serverTime", formatTime(System.currentTimeMillis()))
            put("topics", kotlinx.serialization.json.JsonArray(ALL_TOPICS.filter { it in conn.topics }.map { JsonPrimitive(it) }))
        }
    }
}
