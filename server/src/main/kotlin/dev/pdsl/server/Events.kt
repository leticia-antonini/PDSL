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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** Real-time notifications (spec 6.8). Keeps the open WebSocket connections of every user. */
class EventHub {
    private class Conn(val userId: String, val deviceId: String, val session: WebSocketSession)

    private val conns = ConcurrentHashMap.newKeySet<Conn>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun register(userId: String, deviceId: String, session: WebSocketSession): Any = Conn(userId, deviceId, session).also { conns += it }

    fun unregister(handle: Any) {
        conns.remove(handle)
    }

    fun connectionCount() = conns.size

    /** Sends to every connection of [userId] except the device that caused the change. */
    private fun publish(userId: String, exceptDevice: String, message: JsonObject) {
        val text = message.toString()
        conns.filter { it.userId == userId && it.deviceId != exceptDevice }.forEach { c ->
            scope.launch { runCatching { c.session.send(Frame.Text(text)) } }
        }
    }

    fun progressUpdated(userId: String, progress: ProgressRec) = publish(
        userId, progress.deviceId,
        buildJsonObject {
            put("type", "progress.updated")
            put("progress", json.encodeToJsonElement(ProgressDto.serializer(), progress.dto()))
        },
    )

    fun progressDeleted(userId: String, publicationId: String, deviceId: String) = publish(
        userId, deviceId,
        buildJsonObject {
            put("type", "progress.deleted")
            put("publicationId", publicationId)
            put("deviceId", deviceId)
        },
    )

    /** Closes connections of revoked devices with 4401 (spec 6.8). */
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
    }
}
