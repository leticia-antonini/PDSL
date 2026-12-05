package dev.pdsl.server

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiTest {
    private val dir = Files.createTempDirectory("pdsl-api").toFile()
    private val config = Config(
        port = 0, dataDir = dir.resolve("data"), importDir = dir.resolve("import").also { it.mkdirs() },
        publicUrl = null, adminUsername = null, adminPassword = null, defaultServerName = "Teste", trustProxy = false,
    )
    private val s = createServices(config)

    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject
    private suspend fun HttpResponse.obj() = obj(bodyAsText())
    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content

    private fun app(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { pdslModule(s) }
        block()
    }

    private suspend fun HttpClient.login(user: String, pass: String = "senha-segura", device: String = "Teste"): Pair<String, String> {
        val r = post("/api/v0/sessions") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$user","password":"$pass","device":{"name":"$device","client":"test/1"}}""")
        }
        assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
        val o = r.obj()
        return o.str("token") to o.str("deviceId")
    }

    private fun seedManga(): String {
        val a = Fixtures.pdf(dir.resolve("Berserk 01.pdf"), 10)
        val b = Fixtures.pdf(dir.resolve("Berserk 02.pdf"), 8)
        return s.library.createFromFiles(listOf(b to "Berserk 02.pdf", a to "Berserk 01.pdf"), FileMode.PARTS, title = "Berserk", readingDirection = "rtl")
    }

    @Test
    fun discoveryAndAuth() = app {
        val d = client.get("/.well-known/pdsl").obj()
        assertEquals("0.2", d.str("pdsl"))
        assertEquals("http://localhost/api/v0", d.str("api"))
        assertEquals("invite", d["auth"]!!.jsonObject.str("registration"))

        // Registration requires an invite by default.
        val noInvite = client.post("/api/v0/accounts") { contentType(ContentType.Application.Json); setBody("""{"username":"ana","password":"senha-segura"}""") }
        assertEquals(HttpStatusCode.Forbidden, noInvite.status)
        assertEquals("application/problem+json", noInvite.headers[HttpHeaders.ContentType]?.substringBefore(';'))
        val inv = s.accounts.createInvite("ana")
        val created = client.post("/api/v0/accounts") {
            contentType(ContentType.Application.Json); setBody("""{"username":"ana","password":"senha-segura","invite":"${inv.code}"}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        assertNull(created.obj()["password"])
        val reused = client.post("/api/v0/accounts") {
            contentType(ContentType.Application.Json); setBody("""{"username":"bia","password":"senha-segura","invite":"${inv.code}"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, reused.status)

        // Catalog requires a token.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v0/catalog").status)
        val bad = client.post("/api/v0/sessions") { contentType(ContentType.Application.Json); setBody("""{"username":"ana","password":"errada!!"}""") }
        assertEquals(HttpStatusCode.Unauthorized, bad.status)

        val (token, deviceId) = client.login("ana")
        assertTrue(token.startsWith("pdsl_"))
        assertEquals(HttpStatusCode.OK, client.get("/api/v0/catalog") { bearerAuth(token) }.status)

        val (token2, _) = client.login("ana", device = "Kobo")
        val sessions = client.get("/api/v0/sessions") { bearerAuth(token) }.obj()["sessions"]!!.jsonArray
        assertEquals(2, sessions.size)
        assertEquals(1, sessions.count { it.jsonObject["current"]!!.jsonPrimitive.content == "true" })

        // Remote logout of the first device from the second.
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v0/sessions/$deviceId") { bearerAuth(token2) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v0/catalog") { bearerAuth(token) }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v0/sessions/current") { bearerAuth(token2) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v0/catalog") { bearerAuth(token2) }.status)
    }

    @Test
    fun catalogPublicationsAndDownload() = app {
        s.accounts.createUser("leo", "senha-segura", false)
        val (token, _) = client.login("leo")
        val mangaId = seedManga()
        val epub = Fixtures.epub(dir.resolve("dom.epub"))
        val bookId = s.library.createFromFiles(listOf(epub to "dom.epub"), FileMode.ALTERNATIVES)
        val col = s.library.createCollection("Mangás")
        s.library.setCollections(mangaId, setOf(col.id))

        val root = client.get("/api/v0/catalog") { bearerAuth(token) }.obj()
        val hrefs = root["navigation"]!!.jsonArray.map { it.jsonObject.str("href") }
        assertTrue("/catalog/recent" in hrefs && "/catalog/reading" in hrefs && "/catalog/collections/mangas" in hrefs, hrefs.toString())

        val recent = client.get("/api/v0/catalog/recent?size=1") { bearerAuth(token) }.obj()
        assertEquals(1, recent["publications"]!!.jsonArray.size)
        val next = recent["page"]!!.jsonObject.str("next")
        val page2 = client.get("/api/v0$next") { bearerAuth(token) }.obj()
        assertEquals(1, page2["publications"]!!.jsonArray.size)
        assertEquals(kotlinx.serialization.json.JsonNull, page2["page"]!!.jsonObject["next"])

        val manga = client.get("/api/v0/publications/$mangaId") { bearerAuth(token) }.obj()
        assertEquals("rtl", manga.str("readingDirection"))
        assertEquals("fixed", manga.str("layout"))
        val files = manga["files"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(1, 2), files.map { it["part"]!!.jsonObject["index"]!!.jsonPrimitive.int })
        assertEquals(listOf(10, 8), files.map { it["pages"]!!.jsonPrimitive.int })
        assertNotNull(manga["cover"])

        val book = client.get("/api/v0/publications/$bookId") { bearerAuth(token) }.obj()
        assertEquals("Dom Casmurro", book.str("title"))
        val chapters = book["files"]!!.jsonArray[0].jsonObject["chapters"]!!.jsonArray
        assertEquals("OEBPS/text/cap02.xhtml", chapters[1].jsonObject.str("href"))

        val search = client.get("/api/v0/catalog/search?q=casmurro&format=application/epub%2Bzip") { bearerAuth(token) }.obj()
        assertEquals(bookId, search["publications"]!!.jsonArray.single().jsonObject.str("id"))
        val byAuthor = client.get("/api/v0/catalog/search?author=Machado%20de%20Assis") { bearerAuth(token) }.obj()
        assertEquals(1, byAuthor["publications"]!!.jsonArray.size)
        val inCol = client.get("/api/v0/catalog/collections/mangas") { bearerAuth(token) }.obj()
        assertEquals(mangaId, inCol["publications"]!!.jsonArray.single().jsonObject.str("id"))

        // Covers and downloads require auth; downloads support Range and ETag.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v0/publications/$mangaId/cover").status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v0/publications/$mangaId/cover?size=thumb") { bearerAuth(token) }.status)
        val fileHref = files[0].str("href")
        val full = client.get("/api/v0$fileHref") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, full.status)
        assertEquals("application/pdf", full.headers[HttpHeaders.ContentType])
        assertEquals("\"${files[0].str("sha256")}\"", full.headers[HttpHeaders.ETag])
        val bytes = full.bodyAsBytes()
        assertEquals(files[0]["size"]!!.jsonPrimitive.content.toLong(), bytes.size.toLong())
        val partial = client.get("/api/v0$fileHref") { bearerAuth(token); header(HttpHeaders.Range, "bytes=0-99") }
        assertEquals(HttpStatusCode.PartialContent, partial.status)
        assertEquals(100, partial.bodyAsBytes().size)
        val badRange = client.get("/api/v0$fileHref") { bearerAuth(token); header(HttpHeaders.Range, "bytes=999999999-") }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, badRange.status)
    }

    @Test
    fun progressMostRecentWins() = app {
        s.accounts.createUser("rui", "senha-segura", false)
        val (phone, phoneId) = client.login("rui", device = "Celular")
        val (kobo, koboId) = client.login("rui", device = "Kobo")
        val pubId = seedManga()
        val file = s.library.get(pubId)!!.files.first()

        fun body(page: Int, readAt: String, fileId: String = file.id) =
            """{"fileId":"$fileId","fileSha256":"${file.sha256}","locator":{"type":"page","progression":${page / 18.0},"page":$page,"pages":10},"readAt":"$readAt"}"""

        assertEquals(HttpStatusCode.NotFound, client.get("/api/v0/progress/$pubId") { bearerAuth(phone) }.status)
        val saved = client.put("/api/v0/progress/$pubId") { bearerAuth(phone); contentType(ContentType.Application.Json); setBody(body(4, "2026-12-05T11:40:03.120Z")) }
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        val so = saved.obj()
        assertEquals(phoneId, so.str("deviceId"))
        assertEquals("2026-12-05T11:40:03.120Z", so.str("readAt"))

        // Older position from the Kobo loses, with the current one in the body.
        val stale = client.put("/api/v0/progress/$pubId") { bearerAuth(kobo); contentType(ContentType.Application.Json); setBody(body(2, "2026-12-05T11:30:00.000Z")) }
        assertEquals(HttpStatusCode.Conflict, stale.status)
        val so2 = stale.obj()
        assertEquals("https://pdsl.dev/errors/stale-progress", so2.str("type"))
        assertEquals(4, so2["current"]!!.jsonObject["locator"]!!.jsonObject["page"]!!.jsonPrimitive.int)
        // Same readAt also loses.
        assertEquals(HttpStatusCode.Conflict, client.put("/api/v0/progress/$pubId") { bearerAuth(kobo); contentType(ContentType.Application.Json); setBody(body(5, "2026-12-05T11:40:03.120Z")) }.status)
        // Offsets are accepted (RFC 3339) and normalized to UTC.
        val newer = client.put("/api/v0/progress/$pubId") { bearerAuth(kobo); contentType(ContentType.Application.Json); setBody(body(6, "2026-12-05T08:50:00.000-03:00")) }
        assertEquals(HttpStatusCode.OK, newer.status)
        assertEquals("2026-12-05T11:50:00.000Z", newer.obj().str("readAt"))

        // A clock far in the future is replaced by receivedAt.
        val future = client.put("/api/v0/progress/$pubId") { bearerAuth(phone); contentType(ContentType.Application.Json); setBody(body(7, "2099-01-01T00:00:00.000Z")) }
        val fo = future.obj()
        assertEquals(fo.str("receivedAt"), fo.str("readAt"))

        // Validation.
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/v0/progress/$pubId") { bearerAuth(phone); contentType(ContentType.Application.Json); setBody(body(1, "ontem")) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/v0/progress/$pubId") { bearerAuth(phone); contentType(ContentType.Application.Json); setBody(body(1, "2099-01-01T00:00:00Z", fileId = "file_x")) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/v0/progress/$pubId") { bearerAuth(phone); contentType(ContentType.Application.Json); setBody("{not json") }.status)

        // Batch sync and "Continuar lendo".
        val all = client.get("/api/v0/progress?since=2020-01-01T00:00:00Z") { bearerAuth(kobo) }.obj()
        assertEquals(1, all["progress"]!!.jsonArray.size)
        val later = client.get("/api/v0/progress?since=${fo.str("receivedAt")}") { bearerAuth(kobo) }.obj()
        assertEquals(0, later["progress"]!!.jsonArray.size)
        val reading = client.get("/api/v0/catalog/reading") { bearerAuth(kobo) }.obj()
        assertEquals(pubId, reading["publications"]!!.jsonArray.single().jsonObject.str("id"))

        // Other users never see it.
        s.accounts.createUser("eva", "senha-segura", false)
        val (eva, _) = client.login("eva")
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v0/progress/$pubId") { bearerAuth(eva) }.status)

        // Delete ("ler de novo") shows up for offline devices.
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v0/progress/$pubId") { bearerAuth(phone) }.status)
        val afterDelete = client.get("/api/v0/progress?since=2020-01-01T00:00:00Z") { bearerAuth(kobo) }.obj()
        assertEquals(0, afterDelete["progress"]!!.jsonArray.size)
        assertEquals(pubId, afterDelete["deleted"]!!.jsonArray.single().jsonObject.str("publicationId"))
        assertNotEquals(koboId, phoneId)
    }

    @Test
    fun websocketNotifiesOtherDevicesOnly() = app {
        s.accounts.createUser("ivo", "senha-segura", false)
        val ws = createClient { install(WebSockets) }
        val (phone, _) = client.login("ivo", device = "Celular")
        val (kobo, koboId) = client.login("ivo", device = "Kobo")
        val pubId = seedManga()
        val file = s.library.get(pubId)!!.files.first()

        // Invalid token: closed with 4401.
        ws.webSocket("/api/v0/events") {
            send(Frame.Text("""{"type":"auth","token":"pdsl_nope"}"""))
            val reason = withTimeout(5000) { closeReason.await() }
            assertEquals(4401.toShort(), reason?.code)
        }

        // Kobo listens (auth message); phone listens (header) and must not receive its own change.
        ws.webSocket("/api/v0/events") {
            send(Frame.Text("""{"type":"auth","token":"$kobo"}"""))
            val ready = obj((withTimeout(5000) { incoming.receive() } as Frame.Text).readText())
            assertEquals("ready", ready.str("type"))
            assertEquals(koboId, ready.str("deviceId"))

            ws.webSocket("/api/v0/events", request = { bearerAuth(phone) }) {
                assertEquals("ready", obj((withTimeout(5000) { incoming.receive() } as Frame.Text).readText()).str("type"))
                val r = client.put("/api/v0/progress/$pubId") {
                    bearerAuth(phone); contentType(ContentType.Application.Json)
                    setBody("""{"fileId":"${file.id}","locator":{"type":"page","progression":0.2,"page":3,"pages":10},"readAt":"2026-12-05T12:19:58.010Z"}""")
                }
                assertEquals(HttpStatusCode.OK, r.status)
                delay(300)
                assertTrue(incoming.tryReceive().isFailure, "the device that saved must not be notified")
            }

            val evt = obj((withTimeout(5000) { incoming.receive() } as Frame.Text).readText())
            assertEquals("progress.updated", evt.str("type"))
            assertEquals(3, evt["progress"]!!.jsonObject["locator"]!!.jsonObject["page"]!!.jsonPrimitive.int)

            // Revoking the Kobo closes its connection with 4401.
            s.accounts.revokeSession(koboId)
            s.events.closeDevice(koboId)
            val reason = withTimeout(5000) { closeReason.await() }
            assertEquals(4401.toShort(), reason?.code)
        }
    }

    @Test
    fun adminSetupLoginAndCsrf() = app {
        val noRedirect = createClient { followRedirects = false }
        assertEquals("/admin/setup", noRedirect.get("/admin").headers[HttpHeaders.Location])
        val setup = noRedirect.post("/admin/setup") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("username=chefe&password=senha-segura&server_name=Casa")
        }
        assertEquals(HttpStatusCode.Found, setup.status)
        val cookie = setup.headers.getAll(HttpHeaders.SetCookie)!!.first { it.startsWith(ADMIN_COOKIE) }.substringBefore(';')
        val home = noRedirect.get("/admin") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.OK, home.status)
        assertTrue(home.bodyAsText().contains("Casa"))
        // POST without the CSRF token is refused.
        val noCsrf = noRedirect.post("/admin/collections") {
            header(HttpHeaders.Cookie, cookie); contentType(ContentType.Application.FormUrlEncoded); setBody("title=X")
        }
        assertEquals(HttpStatusCode.Forbidden, noCsrf.status)
        val csrf = Regex("name=\"csrf\" value=\"([^\"]+)\"").find(home.bodyAsText())!!.groupValues[1]
        val ok = noRedirect.post("/admin/collections") {
            header(HttpHeaders.Cookie, cookie); contentType(ContentType.Application.FormUrlEncoded); setBody("csrf=$csrf&title=Quadrinhos")
        }
        assertEquals(HttpStatusCode.Found, ok.status)
        assertEquals("quadrinhos", s.library.collections().single().slug)
        // Every admin page renders.
        val pubId = seedManga()
        s.accounts.createInvite("x")
        for (path in listOf("/admin/publications", "/admin/publications/$pubId", "/admin/publications/new", "/admin/import",
            "/admin/collections", "/admin/users", "/admin/invites", "/admin/settings")) {
            val r = noRedirect.get(path) { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, r.status, path)
        }
        // The admin account also logs in to the app.
        client.login("chefe")
    }
}
