package dev.pdsl.reader

import dev.pdsl.reader.data.Annotation
import dev.pdsl.reader.data.AnnotationManager
import dev.pdsl.reader.data.AnnotationRules
import dev.pdsl.reader.data.CatalogAlert
import dev.pdsl.reader.data.CatalogChange
import dev.pdsl.reader.data.CatalogNotifier
import dev.pdsl.reader.data.LocalAnnotation
import dev.pdsl.reader.data.LocalStore
import dev.pdsl.reader.data.Locator
import dev.pdsl.reader.data.NotificationPrefs
import dev.pdsl.reader.data.PdslApi
import dev.pdsl.reader.data.PubFile
import dev.pdsl.reader.data.Publication
import dev.pdsl.reader.data.ServerEvent
import dev.pdsl.reader.data.Session
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/** API e sincronização da 0.2 contra um servidor simulado. */
class SyncApiTest {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = false
        isLenient = true
    }
    private val requests = mutableListOf<HttpRequestData>()
    private val bodies = mutableListOf<String>()

    private fun api(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): PdslApi {
        val engine = MockEngine { request ->
            requests += request
            bodies += (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
            handler(request)
        }
        val http = HttpClient(engine) {
            expectSuccess = false
            install(ContentNegotiation) { json(this@SyncApiTest.json) }
        }
        return PdslApi(http, json) { API }
    }

    private fun MockRequestHandleScope.ok(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.problem(status: HttpStatusCode, type: String, extra: String = "") =
        respond(
            """{"type":"https://pdsl.dev/errors/$type","title":"x","status":${status.value}$extra}""",
            status, headersOf(HttpHeaders.ContentType, "application/problem+json"),
        )

    private fun store() = LocalStore(File.createTempFile("state", ".json").also { it.delete() }, json)

    /** Escopo cancelado: nada roda em segundo plano, só as chamadas explícitas do teste. */
    private val idle = CoroutineScope(Job().apply { cancel() })

    private val session = Session(
        serverUrl = "http://srv", api = API, serverName = "Casa", username = "leticia", token = "t", deviceId = "dev_1",
        features = setOf("progress", "events", "annotations", "catalog-events", "series", "search"),
    )

    // ------------------------------------------------------------ Listas incrementais (SPEC 4.2.1)

    @Test fun progressFollowsPagesAndReturnsUntil() = runBlocking {
        val api = api { req ->
            when (req.url.parameters["cursor"]) {
                null -> ok("""{"progress":[${progress("p1")}],"deleted":[],"until":"2026-12-05T12:00:00.000Z","page":{"size":1,"next":"/progress?since=x&cursor=c2&until=2026-12-05T12:00:00.000Z"}}""")
                else -> ok("""{"progress":[${progress("p2")}],"deleted":[{"publicationId":"p3","deviceId":"d","deletedAt":"2026-12-05T11:00:00.000Z"}],"until":"2026-12-05T12:00:00.000Z","page":{"size":1,"next":null}}""")
            }
        }
        val page = api.progressSince("2026-12-01T00:00:00.000Z")
        assertEquals(listOf("p1", "p2"), page.progress.map { it.publicationId })
        assertEquals("p3", page.deleted.single().publicationId)
        assertEquals("2026-12-05T12:00:00.000Z", page.until)
        assertEquals("2026-12-01T00:00:00.000Z", requests.first().url.parameters["since"])
    }

    @Test fun invalidCursorRestartsFromTheFirstPage() = runBlocking {
        var cursorCalls = 0
        val api = api { req ->
            if (req.url.parameters["cursor"] != null) {
                cursorCalls++
                problem(HttpStatusCode.BadRequest, "invalid-cursor")
            } else if (cursorCalls == 0) {
                ok("""{"annotations":[],"until":"u1","page":{"size":1,"next":"/annotations?cursor=old"}}""")
            } else {
                ok("""{"annotations":[],"until":"u2","page":{"size":1,"next":null}}""")
            }
        }
        val page = api.annotationsSince("s")
        assertEquals("u2", page.until)
        assertEquals(3, requests.size)
    }

    // ------------------------------------------------------------ Anotações (SPEC 7)

    @Test fun staleAnnotationIsReplacedByCurrent() = runBlocking {
        val api = api { req ->
            if (req.method == HttpMethod.Put) {
                val id = req.url.encodedPath.substringAfterLast('/')
                problem(
                    HttpStatusCode.Conflict, "stale-annotation",
                    extra = ""","current":{"id":"$id","publicationId":"pub_1","kind":"bookmark","createdAt":"2026-12-05T10:00:00.000Z","updatedAt":"2030-01-01T00:00:00.000Z","fileId":"f1","locator":{"type":"page","progression":0.5,"page":5,"pages":10},"note":"do servidor","deviceId":"dev_2"}""",
                )
            } else ok("""{"annotations":[],"until":"u","page":{"size":50,"next":null}}""")
        }
        val store = store()
        store.update { it.copy(annotationsSince = "2026-12-05T09:00:00.000Z") }
        val manager = AnnotationManager(api, store, { session }, MutableSharedFlow(), idle, clock = { Instant.parse("2026-12-05T12:00:00Z") })
        val created = manager.create("pub_1", PubFile("f1", "application/pdf", href = "/files/f1"), Annotation.BOOKMARK, pageLocator(5))
        assertTrue(store.value.annotations.getValue(created.id).dirty)

        manager.syncAll()

        val local = store.value.annotations.getValue(created.id)
        assertFalse(local.dirty)
        assertEquals("do servidor", local.annotation.note)
        // O corpo enviado não leva campos do servidor e tem o UUID no caminho.
        val put = requests.first { it.method == HttpMethod.Put }
        assertTrue(put.url.encodedPath.endsWith("/annotations/${created.id}"))
        assertFalse(bodies[requests.indexOf(put)].contains("receivedAt"))
    }

    @Test fun pullMergesNewerVersionsAndTombstones() = runBlocking {
        val api = api { req ->
            assertEquals("2026-12-05T09:00:00.000Z", req.url.parameters["since"])
            ok(
                """{"annotations":[
                  ${annotation("a1", "2026-12-05T11:00:00.000Z", note = "editada")},
                  {"id":"a2","publicationId":"pub_1","kind":"highlight","createdAt":"2026-12-05T08:00:00.000Z","updatedAt":"2026-12-05T11:30:00.000Z","deleted":true},
                  ${annotation("a3", "2026-12-05T07:00:00.000Z", note = "velha")}
                ],"until":"2026-12-05T12:00:00.000Z","page":{"size":50,"next":null}}""",
            )
        }
        val store = store()
        store.update {
            it.copy(
                annotationsSince = "2026-12-05T09:00:00.000Z",
                annotations = mapOf(
                    "a1" to LocalAnnotation(json.decodeFromString(annotation("a1", "2026-12-05T10:00:00.000Z")), dirty = false),
                    "a2" to LocalAnnotation(json.decodeFromString(annotation("a2", "2026-12-05T10:00:00.000Z")), dirty = false),
                    // Edição local mais nova e ainda pendente vence a versão recebida.
                    "a3" to LocalAnnotation(json.decodeFromString(annotation("a3", "2026-12-05T08:00:00.000Z", note = "minha")), dirty = false),
                ),
            )
        }
        val manager = AnnotationManager(api, store, { session }, MutableSharedFlow(), idle, clock = { Instant.now() })
        manager.syncAll()

        val s = store.value
        assertEquals("editada", s.annotations.getValue("a1").annotation.note)
        assertNull(s.annotations["a2"])
        assertEquals("minha", s.annotations.getValue("a3").annotation.note)
        assertEquals("2026-12-05T12:00:00.000Z", s.annotationsSince)
    }

    @Test fun sinceTooOldDoesAFullSync() = runBlocking {
        val api = api { req ->
            if (req.url.parameters["since"] != null) problem(HttpStatusCode.Gone, "since-too-old")
            else ok("""{"annotations":[${annotation("keep", "2026-12-05T10:00:00.000Z")}],"until":"u-full","page":{"size":50,"next":null}}""")
        }
        val store = store()
        store.update {
            it.copy(
                annotationsSince = "2025-01-01T00:00:00.000Z",
                annotations = mapOf(
                    "keep" to LocalAnnotation(json.decodeFromString(annotation("keep", "2026-12-05T09:00:00.000Z")), dirty = false),
                    "gone" to LocalAnnotation(json.decodeFromString(annotation("gone", "2026-12-05T09:00:00.000Z")), dirty = false),
                ),
            )
        }
        AnnotationManager(api, store, { session }, MutableSharedFlow(), idle, clock = { Instant.now() }).syncAll()
        assertEquals(setOf("keep"), store.value.annotations.keys)
        assertEquals("u-full", store.value.annotationsSince)
    }

    @Test fun mergeRuleKeepsTheMostRecent() {
        val old = json.decodeFromString<Annotation>(annotation("x", "2026-12-05T10:00:00.000Z", note = "a"))
        val new = old.copy(updatedAt = "2026-12-05T10:00:01.000Z", note = "b")
        val map = mapOf("x" to LocalAnnotation(new, dirty = true))
        assertEquals("b", AnnotationRules.merge(map, old).getValue("x").annotation.note)
        assertEquals(new, AnnotationRules.merge(mapOf("x" to LocalAnnotation(old, false)), new).getValue("x").annotation)
    }

    @Test fun uuidV7IsLowercaseVersion7() {
        val id = AnnotationManager.uuidV7(Instant.parse("2026-12-05T12:00:00Z").toEpochMilli())
        assertTrue(id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))
        assertTrue(id.startsWith("01a2"))
    }

    // ------------------------------------------------------------ Notificações (SPEC 8.7)

    @Test fun firstPollOnlyMarksTheStartAndLiveEventsAreNotRepeated() = runBlocking {
        var polls = 0
        val change = """{"id":"chg_1","at":"2026-12-05T12:30:00.000Z","type":"publication.updated",
            "publication":{"id":"pub_b","title":"Berserk","series":{"id":"ser_b","name":"Berserk","position":1}},
            "fields":["files"],"newParts":[{"fileId":"f4","mediaType":"application/pdf","part":{"index":4,"number":4}}]}"""
        val api = api { req ->
            polls++
            if (req.url.parameters["since"] == null) ok("""{"changes":[],"until":"u1","page":{"size":50,"next":null}}""")
            else ok("""{"changes":[$change],"until":"u2","page":{"size":50,"next":null}}""")
        }
        val store = store()
        store.update { it.copy(progress = mapOf("pub_b" to dev.pdsl.reader.data.LocalProgress(json.decodeFromString(progress("pub_b")), false))) }
        val posted = mutableListOf<CatalogAlert>()
        val notifier = CatalogNotifier(api, store, { session }, { NotificationPrefs() }, { posted += it })

        notifier.poll()
        assertEquals("u1", store.value.catalogSince)
        assertTrue(posted.isEmpty())

        notifier.poll()
        assertEquals("u2", store.value.catalogSince)
        assertEquals("Capítulo 4 disponível", posted.single().text)

        // O mesmo evento pelo WebSocket não notifica de novo.
        notifier.onLive(json.decodeFromString<CatalogChange>(change))
        assertEquals(1, posted.size)
        assertEquals(2, polls)
    }

    @Test fun webSocketCatalogEventIsParsed() {
        val text = """{"type":"publication.added","id":"chg_9","at":"2026-12-05T12:30:02.118Z","publication":{"id":"pub_9","title":"Novo"}}"""
        val change = json.decodeFromString<CatalogChange>(text)
        assertEquals(CatalogChange.ADDED, change.type)
        assertEquals("pub_9", change.targetId)
        assertTrue(ServerEvent.CatalogChanged(change).change.newParts.isEmpty())
    }

    companion object {
        const val API = "http://srv/api/v0"

        fun pageLocator(page: Int) = Locator(type = Locator.TYPE_PAGE, progression = page / 10.0, page = page, pages = 10)

        fun progress(id: String) =
            """{"publicationId":"$id","fileId":"f1","locator":{"type":"page","progression":0.1,"page":1,"pages":10},"readAt":"2026-12-05T10:00:00.000Z","deviceId":"d","receivedAt":"2026-12-05T10:00:00.000Z"}"""

        fun annotation(id: String, updatedAt: String, note: String? = null) =
            """{"id":"$id","publicationId":"pub_1","kind":"bookmark","createdAt":"2026-12-05T06:00:00.000Z","updatedAt":"$updatedAt","fileId":"f1","locator":{"type":"page","progression":0.5,"page":5,"pages":10}${note?.let { ",\"note\":\"$it\"" } ?: ""}}"""
    }
}
