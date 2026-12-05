package dev.pdsl.server

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tests for what changed in PDSL 0.2. */
class Api02Test {
    private val dir = Files.createTempDirectory("pdsl-02").toFile()
    private val config = Config(
        port = 0, dataDir = dir.resolve("data"), importDir = null,
        publicUrl = null, adminUsername = null, adminPassword = null, defaultServerName = "Teste", trustProxy = false,
    )
    private val s by lazy { createServices(config) }

    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject
    private suspend fun HttpResponse.obj() = obj(bodyAsText())
    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content
    private fun JsonObject.arr(k: String) = this[k]!!.jsonArray.map { it.jsonObject }

    private fun app(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { pdslModule(s) }
        block()
    }

    private suspend fun HttpClient.login(user: String, device: String = "Teste"): Pair<String, String> {
        if (s.accounts.listUsers().none { it.username == user }) s.accounts.createUser(user, "senha-segura", false)
        val r = post("/api/v0/sessions") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$user","password":"senha-segura","device":{"name":"$device"}}""")
        }
        val o = r.obj()
        return o.str("token") to o.str("deviceId")
    }

    private var n = 0
    private fun pdf(name: String, pages: Int = 3) = Fixtures.pdf(dir.resolve("${n++}-$name"), pages) to name

    /** Publication with a single PDF, then metadata set by "admin". */
    private fun pub(title: String, series: String? = null, position: Double? = null, language: String? = null, authors: List<String> = emptyList(),
                    identifiers: List<Identifier> = emptyList(), published: String? = null, cbz: Boolean = false): String {
        val file = if (cbz) Fixtures.cbz(dir.resolve("${n++}.cbz")) to "$title.cbz" else pdf("$title.pdf")
        val id = s.library.createFromFiles(listOf(file), FileMode.ALTERNATIVES, title = title)
        val seriesId = series?.let { s.library.findOrCreateSeries(it, language) }
        val p = s.library.get(id)!!
        s.library.updateMeta(
            id,
            PubMeta(
                title = title, authors = authors.map { Author(it, "author") }, seriesId = seriesId, seriesPosition = position, language = language,
                identifiers = identifiers, published = published, readingDirection = p.readingDirection, layout = p.layout,
            ),
        )
        return id
    }

    private suspend fun HttpClient.getJson(url: String, token: String) = get(url) { bearerAuth(token) }

    @Test
    fun identifierNormalization() {
        fun norm(s: String) = Identifiers.parse(s).getOrNull()?.let { "${it.scheme}:${it.value}" }
        assertEquals("isbn:9788573517897", norm("ISBN: 978-85-7351-789-7"))
        assertEquals("isbn:9788535914849", norm("isbn:85-359-1484-6"))
        assertNull(norm("isbn:9788573517890"))
        assertEquals("issn:0028-0836", norm("issn:00280836"))
        assertEquals("doi:10.1000/xyz123", norm("doi:https://doi.org/10.1000/XYZ123"))
        assertEquals("mangadex:801513ba-a712-498c-8f57-cae55b38cc92", norm("mangadex:801513BA-A712-498C-8F57-CAE55B38CC92"))
        assertEquals("openlibrary:OL24275237M", norm("openlibrary:ol24275237m"))
        assertEquals("comicvine:4050-18166", norm("comicvine:4050-18166"))
        assertNull(norm("calibre:12"))
        assertEquals("x-calibre:12", norm("x-calibre:12"))
        assertNull(norm("anilist:abc"))
    }

    @Test
    fun discoveryAndPaginationRules() = app {
        val d = client.get("/.well-known/pdsl").obj()
        assertEquals("0.2", d.str("pdsl"))
        assertTrue(d["features"]!!.jsonArray.map { it.jsonPrimitive.content }.containsAll(listOf("annotations", "series", "catalog-events")))
        assertEquals(100, d["limits"]!!.jsonObject["pageSize"]!!.jsonPrimitive.int)
        assertTrue("identifier" in d["search"]!!.jsonObject["filters"]!!.jsonArray.map { it.jsonPrimitive.content })

        val (t, _) = client.login("ana")
        repeat(3) { pub("Livro $it") }
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/api/v0/catalog/recent?size=0", t).status)
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/api/v0/catalog/recent?size=abc", t).status)
        val bad = client.getJson("/api/v0/catalog/recent?cursor=lixo", t)
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertEquals("https://pdsl.dev/errors/invalid-cursor", bad.obj().str("type"))
        assertEquals(100, client.getJson("/api/v0/catalog/recent?size=5000", t).obj()["page"]!!.jsonObject["size"]!!.jsonPrimitive.int)

        // Keyset: a publication added between pages neither repeats nor shifts the next page.
        val p1 = client.getJson("/api/v0/catalog/recent?size=2", t).obj()
        assertEquals(3, p1["page"]!!.jsonObject["total"]!!.jsonPrimitive.int)
        val seen = p1.arr("publications").map { it.str("id") }.toMutableList()
        pub("Livro novo")
        val next = p1["page"]!!.jsonObject.str("next")
        // A cursor belongs to its query: reusing it with other filters is invalid.
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/api/v0/catalog/search?cursor=" + next.substringAfter("cursor=").substringBefore("&"), t).status)
        val p2 = client.getJson("/api/v0$next", t).obj()
        seen += p2.arr("publications").map { it.str("id") }
        assertEquals(3, seen.toSet().size)
        assertEquals(JsonNull, p2["page"]!!.jsonObject["next"])
    }

    @Test
    fun searchFiltersAndSort() = app {
        val (t, _) = client.login("bia")
        val a = pub("São Bernardo", authors = listOf("Graciliano Ramos"), language = "pt-BR", published = "1934-01-01",
            identifiers = listOf(Identifiers.parse("isbn:9788535914849").getOrThrow()))
        val b = pub("Vidas Secas", authors = listOf("Graciliano Ramos"), language = "pt", published = "1938-01-01")
        val c = pub("Dubliners", authors = listOf("James Joyce"), language = "en", published = "1914-01-01", cbz = true)
        fun ids(o: JsonObject) = o.arr("publications").map { it.str("id") }

        assertEquals(listOf(a), ids(client.getJson("/api/v0/catalog/search?q=sao+bern", t).obj()))
        assertEquals(setOf(a, b), ids(client.getJson("/api/v0/catalog/search?language=pt", t).obj()).toSet())
        assertEquals(listOf(a), ids(client.getJson("/api/v0/catalog/search?language=PT-br", t).obj()))
        assertEquals(setOf(a, b), ids(client.getJson("/api/v0/catalog/search?author=graciliano%20ramos", t).obj()).toSet())
        assertEquals(setOf(a, b, c), ids(client.getJson("/api/v0/catalog/search?author=Graciliano%20Ramos&author=James%20Joyce", t).obj()).toSet())
        assertEquals(listOf(c), ids(client.getJson("/api/v0/catalog/search?format=application/vnd.comicbook%2Bzip", t).obj()))
        assertEquals(listOf(b), ids(client.getJson("/api/v0/catalog/search?author=Graciliano%20Ramos&language=pt&format=application/pdf&q=secas", t).obj()))
        // ISBN-10 is normalized before comparing.
        assertEquals(listOf(a), ids(client.getJson("/api/v0/catalog/search?identifier=isbn:85-359-1484-6", t).obj()))
        assertEquals(emptyList(), ids(client.getJson("/api/v0/catalog/search?identifier=nada:1", t).obj()))
        // Sorts.
        assertEquals(listOf(c, a, b), ids(client.getJson("/api/v0/catalog/search?sort=title", t).obj()))
        assertEquals(listOf(b, a, c), ids(client.getJson("/api/v0/catalog/search?sort=published", t).obj()))
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/api/v0/catalog/search?sort=popular", t).status)
        // page.next keeps repeated filters.
        val first = client.getJson("/api/v0/catalog/search?author=Graciliano%20Ramos&author=James%20Joyce&size=1&sort=title", t).obj()
        val next = first["page"]!!.jsonObject.str("next")
        assertEquals(2, Regex("author=").findAll(next).count())
        assertEquals(listOf(a), ids(client.getJson("/api/v0$next", t).obj()))
    }

    @Test
    fun seriesObjectsOrderAndIdentifiers() = app {
        val (t, _) = client.login("caio")
        val v10 = pub("Berserk 10", series = "Berserk", position = 10.0)
        val v2 = pub("Berserk 2", series = "Berserk", position = 2.0)
        val extra = pub("Berserk extra", series = "Berserk")
        val v105 = pub("Berserk 10.5", series = "Berserk", position = 10.5)
        val serId = s.library.get(v2)!!.seriesId!!
        s.library.updateSeries(
            serId,
            SeriesMeta("Berserk", status = "ongoing", totalVolumes = 42, identifiers = listOf(Identifiers.parse("anilist:30002").getOrThrow())),
        )

        val pubJson = client.getJson("/api/v0/publications/$v2", t).obj()
        assertEquals(serId, pubJson["series"]!!.jsonObject.str("id"))

        val ser = client.getJson("/api/v0/series/$serId", t).obj()
        assertEquals(4, ser["publicationCount"]!!.jsonPrimitive.int)
        assertEquals("ongoing", ser.str("status"))
        assertNotNull(ser["cover"]!!.jsonObject)
        assertEquals(HttpStatusCode.OK, client.getJson("/api/v0/series/$serId/cover?size=thumb", t).status)

        val vols = client.getJson("/api/v0/series/$serId/publications", t).obj()
        assertEquals("series:$serId", vols.str("id"))
        assertEquals(listOf(v2, v10, v105, extra), vols.arr("publications").map { it.str("id") })

        val list = client.getJson("/api/v0/series?identifier=anilist:30002", t).obj()
        assertEquals(listOf(serId), list.arr("series").map { it.str("id") })
        assertEquals(4, client.getJson("/api/v0/catalog/search?identifier=anilist:30002", t).obj().arr("publications").size)
        assertEquals(4, client.getJson("/api/v0/catalog/search?seriesId=$serId", t).obj().arr("publications").size)
        assertEquals(4, client.getJson("/api/v0/catalog/search?series=berserk", t).obj().arr("publications").size)
        assertEquals(HttpStatusCode.BadRequest, client.getJson("/api/v0/series?sort=x", t).status)
        assertEquals(HttpStatusCode.NotFound, client.getJson("/api/v0/series/ser_nada", t).status)
        val nav = client.getJson("/api/v0/catalog/series", t).obj().arr("navigation")
        assertEquals("/series/$serId/publications", nav.single().str("href"))

        // ComicInfo series becomes a series object on upload.
        val xml = "<ComicInfo><Title>Volume 1</Title><Series>Turma</Series><Number>1</Number></ComicInfo>"
        val cbz = s.library.createFromFiles(listOf(Fixtures.cbz(dir.resolve("t.cbz"), xml) to "t.cbz"), FileMode.ALTERNATIVES)
        assertEquals("Turma", s.library.get(cbz)!!.seriesName)
    }

    @Test
    fun annotationsLifecycle() = app {
        val (phone, _) = client.login("dani", "Celular")
        val (kobo, koboId) = client.login("dani", "Kobo")
        val pubId = pub("Anotado")
        val file = s.library.get(pubId)!!.files.single()
        val id = "0193a4f9-1d02-7f11-8a6b-55e0c1d2e3f4"
        fun hl(updatedAt: String, color: String = "blue", extra: String = "") = """{"publicationId":"$pubId","fileId":"${file.id}","kind":"highlight",
            "locator":{"type":"page","progression":0.5,"page":2,"pages":3},"rects":[{"x":0.1,"y":0.2,"w":0.5,"h":0.05}],
            "color":"$color","createdAt":"2026-12-05T11:50:00.000Z","updatedAt":"$updatedAt"$extra}"""
        suspend fun putA(token: String, body: String, aid: String = id) = client.put("/api/v0/annotations/$aid") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(body)
        }

        val ws = createClient { install(WebSockets) }
        ws.webSocket("/api/v0/events") {
            send(Frame.Text("""{"type":"auth","token":"$kobo"}"""))
            val ready = obj((withTimeout(5000) { incoming.receive() } as Frame.Text).readText())
            assertEquals(listOf("progress", "annotations"), ready["topics"]!!.jsonArray.map { it.jsonPrimitive.content })

            val created = putA(phone, hl("2026-12-05T11:50:00.000Z"))
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val evt = obj((withTimeout(5000) { incoming.receive() } as Frame.Text).readText())
            assertEquals("annotation.updated", evt.str("type"))
            assertEquals(id, evt["annotation"]!!.jsonObject.str("id"))

            // Resend after a network failure: 200, nothing written, no event.
            assertEquals(HttpStatusCode.OK, putA(phone, hl("2026-12-05T11:50:00.000Z")).status)
            delay(200)
            assertTrue(incoming.tryReceive().isFailure)
        }
        // Same updatedAt with other content, or older: 409 with current.
        val stale = putA(kobo, hl("2026-12-05T11:50:00.000Z", color = "pink"))
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals("https://pdsl.dev/errors/stale-annotation", stale.obj().str("type"))
        assertEquals("blue", stale.obj()["current"]!!.jsonObject.str("color"))
        val newer = putA(kobo, hl("2026-12-05T12:00:00.000Z", color = "pink"))
        assertEquals(HttpStatusCode.OK, newer.status)
        assertEquals(koboId, newer.obj().str("deviceId"))

        // Validation.
        assertEquals(HttpStatusCode.BadRequest, putA(phone, hl("2026-12-05T13:00:00Z"), aid = id.uppercase()).status)
        assertEquals(HttpStatusCode.BadRequest, putA(phone, hl("2026-12-05T13:00:00Z").replace("\"w\":0.5", "\"w\":0.95")).status)
        assertEquals(HttpStatusCode.BadRequest, putA(phone, hl("2026-12-05T13:00:00Z").replace(pubId, "pub_outra")).status)
        val epubNoEnd = """{"publicationId":"$pubId","fileId":"${file.id}","kind":"highlight","locator":{"type":"epub","progression":0.1,"href":"a.xhtml","chapterProgression":0.2,"text":{"highlight":"x"}},"createdAt":"2026-12-05T11:00:00Z","updatedAt":"2026-12-05T11:00:00Z"}"""
        assertEquals(HttpStatusCode.BadRequest, putA(phone, epubNoEnd, aid = "0193a4f9-1d02-7f11-8a6b-55e0c1d2e3f5").status)
        val note = """{"publicationId":"pub_nada","fileId":"f","kind":"note","locator":{"type":"page","progression":0.1,"page":1,"pages":3},"note":"oi","createdAt":"2026-12-05T11:00:00Z","updatedAt":"2026-12-05T11:00:00Z"}"""
        assertEquals(HttpStatusCode.NotFound, putA(phone, note, aid = "0193a4f9-1d02-7f11-8a6b-55e0c1d2e3f6").status)

        // A bookmark earlier in the book comes first in reading order.
        val bm = "0193a4f9-1d02-7f11-8a6b-55e0c1d2e3f7"
        val bmBody = """{"publicationId":"$pubId","fileId":"${file.id}","kind":"bookmark","locator":{"type":"page","progression":0.1,"page":1,"pages":3},"createdAt":"2026-12-05T11:00:00Z","updatedAt":"2026-12-05T11:00:00Z"}"""
        assertEquals(HttpStatusCode.Created, putA(phone, bmBody, aid = bm).status)
        val byPub = client.getJson("/api/v0/annotations?publicationId=$pubId", phone).obj()
        assertEquals(listOf(bm, id), byPub.arr("annotations").map { it.str("id") })
        assertNull(byPub["until"])

        val all = client.getJson("/api/v0/annotations", phone).obj()
        val until = all.str("until")
        // Delete the highlight: tombstone shows up with since, not in the full list.
        val del = """{"publicationId":"$pubId","kind":"highlight","createdAt":"2026-12-05T11:50:00.000Z","updatedAt":"2026-12-05T12:30:00.000Z","deleted":true}"""
        assertEquals(HttpStatusCode.OK, putA(phone, del).status)
        val since = client.getJson("/api/v0/annotations?since=$until", kobo).obj()
        val tomb = since.arr("annotations").single()
        assertEquals(true, tomb["deleted"]!!.jsonPrimitive.content.toBoolean())
        assertNull(tomb["rects"])
        assertEquals(listOf(bm), client.getJson("/api/v0/annotations", kobo).obj().arr("annotations").map { it.str("id") })
        assertEquals(HttpStatusCode.OK, client.getJson("/api/v0/annotations/$id", kobo).status)

        // Other users never see them.
        val (eva, _) = client.login("eva")
        assertEquals(HttpStatusCode.NotFound, client.getJson("/api/v0/annotations/$bm", eva).status)
        assertEquals(0, client.getJson("/api/v0/annotations", eva).obj().arr("annotations").size)

        // Annotations survive the publication's removal.
        s.library.deletePublication(pubId)
        assertEquals(HttpStatusCode.OK, client.getJson("/api/v0/annotations/$bm", phone).status)
    }

    @Test
    fun catalogChangesAndEvents() = app {
        val (t, _) = client.login("eli")
        val start = client.getJson("/api/v0/catalog/changes", t).obj()
        assertEquals(0, start.arr("changes").size)
        assertEquals(JsonNull, start["page"]!!.jsonObject["next"])
        val until0 = start.str("until")

        // A publication created with several parts is one publication.added.
        val manga = s.library.createFromFiles(listOf(pdf("Cap 1.pdf"), pdf("Cap 2.pdf")), FileMode.PARTS, title = "One Piece")
        val c1 = client.getJson("/api/v0/catalog/changes?since=$until0", t).obj()
        val added = c1.arr("changes").single()
        assertEquals("publication.added", added.str("type"))
        assertEquals(2, added["publication"]!!.jsonObject.arr("files").size)
        assertNull(added["fields"])

        // New chapters after that: publication.updated with newParts, grouped into one change.
        val ws = createClient { install(WebSockets) }
        ws.webSocket("/api/v0/events", request = { bearerAuth(t) }) {
            withTimeout(5000) { incoming.receive() }
            send(Frame.Text("""{"type":"subscribe","topics":["catalog","nada"]}"""))
            val ready = obj((withTimeout(5000) { incoming.receive() } as Frame.Text).readText())
            assertEquals(listOf("catalog"), ready["topics"]!!.jsonArray.map { it.jsonPrimitive.content })
            s.changes.flush(force = true) // the added change was already read via the API; it is still delivered once

            val (f3, n3) = pdf("Cap 3.pdf")
            val (f4, n4) = pdf("Cap 4.pdf")
            s.library.addFile(manga, f3, n3, PartDto(3, 3.0, null))
            s.library.addFile(manga, f4, n4, PartDto(4, 4.0, null))
            s.changes.flush(force = true)
            val events = mutableListOf<JsonObject>()
            withTimeout(5000) {
                while (events.none { it.str("type") == "publication.updated" }) events += obj((incoming.receive() as Frame.Text).readText())
            }
            val upd = events.last()
            assertEquals(listOf(3, 4), upd.arr("newParts").map { it["part"]!!.jsonObject["index"]!!.jsonPrimitive.int })
            assertTrue("files" in upd["fields"]!!.jsonArray.map { it.jsonPrimitive.content })

            val c2 = client.getJson("/api/v0/catalog/changes?since=${c1.str("until")}", t).obj()
            assertEquals(listOf(upd.str("id")), c2.arr("changes").map { it.str("id") })

            s.library.deletePublication(manga)
            s.changes.flush(force = true)
            val removed = obj((withTimeout(5000) { incoming.receive() } as Frame.Text).readText())
            assertEquals("publication.removed", removed.str("type"))
            assertEquals(manga, removed.str("publicationId"))
            assertFalse(removed.containsKey("publication"))
        }
    }

    @Test
    fun progressUntilAndGone() = app {
        val (t, _) = client.login("fe")
        val pubId = pub("Progresso")
        val file = s.library.get(pubId)!!.files.single()
        val first = client.getJson("/api/v0/progress", t).obj()
        assertEquals(0, first.arr("progress").size)
        assertEquals(0, first.arr("deleted").size)
        val until = first.str("until")
        client.put("/api/v0/progress/$pubId") {
            bearerAuth(t); contentType(ContentType.Application.Json)
            setBody("""{"fileId":"${file.id}","locator":{"type":"page","progression":0.5,"page":2,"pages":3},"readAt":"2026-12-05T12:00:00Z"}""")
        }
        val next = client.getJson("/api/v0/progress?since=$until", t).obj()
        assertEquals(1, next.arr("progress").size)
        assertTrue(next.str("until") > until)
        // Nothing new since the last until.
        assertEquals(0, client.getJson("/api/v0/progress?since=${next.str("until")}", t).obj().arr("progress").size)

        // Nothing discarded yet: an old since still works.
        assertEquals(HttpStatusCode.OK, client.getJson("/api/v0/progress?since=2020-01-01T00:00:00Z", t).status)
        client.delete("/api/v0/progress/$pubId") { bearerAuth(t) }
        s.changes.purge(now = System.currentTimeMillis() + 400L * 24 * 3600 * 1000)
        val gone = client.getJson("/api/v0/progress?since=$until", t)
        assertEquals(HttpStatusCode.Gone, gone.status)
        assertEquals("https://pdsl.dev/errors/since-too-old", gone.obj().str("type"))
        assertEquals(HttpStatusCode.OK, client.getJson("/api/v0/progress", t).status)
    }

    @Test
    fun upgradesA01Database() {
        val dbFile = config.dbFile.also { it.parentFile.mkdirs() }
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
            c.createStatement().use { st ->
                st.execute("CREATE TABLE schema_version (version INTEGER NOT NULL)")
                st.execute("INSERT INTO schema_version VALUES (1)")
                Db.MIGRATIONS[0].split(";").filter { it.isNotBlank() }.forEach(st::execute)
                st.execute(
                    """INSERT INTO publications (id, title, authors_json, series_name, series_position, identifiers_json, added_at, updated_at)
                       VALUES ('pub_a', 'Berserk 1', '[{"name":"Kentaro Miura","role":"author"}]', 'Berserk', 1,
                       '[{"scheme":"ISBN","value":"85-359-1484-6"},{"scheme":"isbn","value":"123"},{"scheme":"uuid","value":"abc"}]', 1, 1)""",
                )
            }
        }
        val p = s.library.get("pub_a")!!
        assertEquals("Berserk", p.seriesName)
        assertNotNull(p.seriesId)
        assertEquals(listOf("isbn:9788535914849", "x-uuid:abc"), p.identifiers.map { "${it.scheme}:${it.value}" })
        val found = s.library.search(SearchQuery(authors = listOf("kentaro miura")), PageRequest(10, null, "")).items
        assertEquals(listOf("pub_a"), found.map { it.id })
    }
}
