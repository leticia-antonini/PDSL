package dev.pdsl.reader.data

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

sealed interface ServerEvent {
    data class Ready(val deviceId: String?, val serverTime: String?, val topics: List<String>? = null) : ServerEvent
    data class ProgressUpdated(val progress: Progress) : ServerEvent
    data class ProgressDeleted(val publicationId: String, val deviceId: String?, val deletedAt: String? = null) : ServerEvent
    /** Novo na 0.2 (tópico `annotations`). */
    data class AnnotationUpdated(val annotation: Annotation) : ServerEvent
    /** `publication.added`, `publication.updated` ou `publication.removed` (tópico `catalog`). */
    data class CatalogChanged(val change: CatalogChange) : ServerEvent
}

enum class EventsStatus { Off, Connecting, Connected }

/**
 * Canal de notificações em tempo real (SPEC 6.8). Só recebe: gravar progresso continua
 * sendo via `PUT /progress`. Reconecta com espera exponencial de 1 s até 60 s.
 */
class EventsClient(
    private val http: HttpClient,
    private val json: Json,
    private val sessions: SessionStore,
    private val scope: CoroutineScope,
    private val onUnauthorized: () -> Unit,
) {
    private val _events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<ServerEvent> = _events

    private val _status = MutableStateFlow(EventsStatus.Off)
    val status: StateFlow<EventsStatus> = _status.asStateFlow()

    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { runLoop() }
    }

    fun stop() {
        job?.cancel()
        job = null
        _status.value = EventsStatus.Off
    }

    private suspend fun runLoop() {
        var backoffMs = 1_000L
        while (true) {
            val session = sessions.current
            if (session == null || !session.hasEvents) {
                _status.value = EventsStatus.Off
                return
            }
            _status.value = EventsStatus.Connecting
            var closeCode: Short? = null
            try {
                http.webSocket(urlString = eventsUrl(session.api), request = { bearer(session.token) }) {
                    send(Frame.Text(json.encodeToString(JsonObject.serializer(), buildJsonObject {
                        put("type", "auth")
                        put("token", session.token)
                        put("topics", buildJsonArray { topicsFor(session).forEach { add(it) } })
                    })))
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val event = parse(frame.readText()) ?: continue
                        if (event is ServerEvent.Ready) {
                            _status.value = EventsStatus.Connected
                            backoffMs = 1_000L
                        }
                        _events.emit(event)
                    }
                    closeCode = closeReason.await()?.code
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "WebSocket caiu: ${e.message}")
            }
            _status.value = EventsStatus.Connecting
            if (closeCode == CLOSE_UNAUTHORIZED) {
                _status.value = EventsStatus.Off
                onUnauthorized()
                return
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        }
    }

    private fun parse(text: String): ServerEvent? = runCatching {
        val obj = json.parseToJsonElement(text).jsonObject
        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
            "ready" -> ServerEvent.Ready(
                deviceId = obj["deviceId"]?.jsonPrimitive?.contentOrNull,
                serverTime = obj["serverTime"]?.jsonPrimitive?.contentOrNull,
                topics = (obj["topics"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull },
            )
            "progress.updated" -> ServerEvent.ProgressUpdated(
                json.decodeFromJsonElement(Progress.serializer(), obj.getValue("progress")),
            )
            "progress.deleted" -> ServerEvent.ProgressDeleted(
                publicationId = obj.getValue("publicationId").jsonPrimitive.content,
                deviceId = obj["deviceId"]?.jsonPrimitive?.contentOrNull,
                deletedAt = obj["deletedAt"]?.jsonPrimitive?.contentOrNull,
            )
            "annotation.updated" -> ServerEvent.AnnotationUpdated(
                json.decodeFromJsonElement(Annotation.serializer(), obj.getValue("annotation")),
            )
            // O evento de catálogo é o próprio objeto de mudança (SPEC 8.4), com `type` = tipo da mudança.
            CatalogChange.ADDED, CatalogChange.UPDATED, CatalogChange.REMOVED -> ServerEvent.CatalogChanged(
                json.decodeFromJsonElement(CatalogChange.serializer(), obj),
            )
            else -> null // tipos desconhecidos são ignorados (SPEC 6.8)
        }
    }.getOrNull()

    companion object {
        private const val TAG = "PdslEvents"
        const val CLOSE_UNAUTHORIZED: Short = 4401

        /** Tópicos pedidos no `auth` conforme as capacidades do servidor (SPEC 8.3). */
        fun topicsFor(session: Session): List<String> = buildList {
            if (session.hasProgress) add("progress")
            if (session.hasAnnotations) add("annotations")
            if (session.hasCatalogEvents) add("catalog")
        }

        fun eventsUrl(api: String): String {
            val base = api.trimEnd('/')
            val ws = when {
                base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
                base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
                else -> base
            }
            return "$ws/events"
        }
    }
}

