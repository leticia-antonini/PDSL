package dev.pdsl.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.EntityTagVersion
import io.ktor.server.http.content.LocalFileContent
import io.ktor.http.content.versions
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

const val API_PATH = "/api/v0"
const val PROTOCOL_VERSION = "0.2"

val FEATURES = listOf("search", "progress", "events", "annotations", "series", "catalog-events")
val SEARCH_FILTERS = listOf("q", "author", "series", "seriesId", "language", "format", "identifier")
val SEARCH_SORTS = listOf("relevance", "title", "added", "published", "series")

/** Everything the routes need. */
class Services(
    val config: Config,
    val db: Db,
    val accounts: Accounts,
    val library: Library,
    val progress: ProgressStore,
    val events: EventHub,
    val annotations: AnnotationStore,
    val changes: CatalogChanges,
    val loginLimiter: LoginLimiter = LoginLimiter(),
)

fun ApplicationCall.baseUrl(config: Config): String {
    config.publicUrl?.let { return it }
    val o = request.origin
    val defaultPort = (o.scheme == "http" && o.serverPort == 80) || (o.scheme == "https" && o.serverPort == 443)
    return "${o.scheme}://${o.serverHost}${if (defaultPort) "" else ":" + o.serverPort}"
}

private fun ApplicationCall.bearer(): String? =
    request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()

fun ApplicationCall.requireAuth(s: Services): Principal {
    val token = bearer() ?: throw unauthorized()
    return s.accounts.authenticate(token) ?: throw unauthorized()
}

private suspend fun <T> ApplicationCall.body(ser: KSerializer<T>): T {
    val text = receiveText()
    return try {
        json.decodeFromString(ser, text)
    } catch (e: Exception) {
        throw badRequest("JSON inválido: ${e.message?.lineSequence()?.firstOrNull()}")
    }
}

private suspend inline fun <reified T> ApplicationCall.respondJson(value: T, status: HttpStatusCode = HttpStatusCode.OK) {
    respondText(json.encodeToString(kotlinx.serialization.serializer<T>(), value), ContentType.Application.Json, status)
}

// ---- pagination (spec 4.2)

fun invalidCursor() = ProblemException(HttpStatusCode.BadRequest, "invalid-cursor", "Cursor inválido", "Recomece da primeira página.")

/** Hash of the request's filters (all parameters except cursor and size), so a cursor only works for its own query. */
private fun ApplicationCall.queryHash(path: String): String {
    val params = request.queryParameters.entries().filter { it.key != "cursor" && it.key != "size" && it.key != "until" }
        .flatMap { e -> e.value.map { e.key to it } }.sortedWith(compareBy({ it.first }, { it.second }))
    return sha256Hex(path + "?" + params.joinToString("&") { "${it.first}=${it.second}" }).take(16)
}

private fun ApplicationCall.pageRequest(path: String): PageRequest {
    val sizeText = request.queryParameters["size"]
    val size = if (sizeText == null) Cursors.DEFAULT_SIZE else {
        val n = sizeText.toIntOrNull() ?: throw badRequest("size deve ser um inteiro a partir de 1.")
        if (n < 1) throw badRequest("size deve ser um inteiro a partir de 1.")
        minOf(n, Cursors.MAX_SIZE)
    }
    val hash = queryHash(path)
    val after = request.queryParameters["cursor"]?.let {
        try {
            Cursors.decode(it, hash)
        } catch (_: InvalidCursor) {
            throw invalidCursor()
        }
    }
    return PageRequest(size, after, hash)
}

/** page.next keeping every filter of the original request (spec 4.2). [extra] adds parameters such as `until`. */
private fun ApplicationCall.pageInfo(path: String, req: PageRequest, page: Page<*>, extra: Map<String, String> = emptyMap()): PageInfo {
    val next = page.nextKeys?.let { keys ->
        val params = request.queryParameters.entries()
            .filter { it.key != "cursor" && it.key != "size" && it.key !in extra }
            .flatMap { e -> e.value.map { e.key to it } } + extra.toList() +
            listOf("cursor" to Cursors.encode(keys, req.queryHash), "size" to req.size.toString())
        path + "?" + params.joinToString("&") { (k, v) -> k.encodeURLParameter() + "=" + v.encodeURLParameter() }
    }
    return PageInfo(req.size, next, page.total)
}

/** Runs a keyset query, turning a malformed cursor into the protocol error. */
private inline fun <T> paged(block: () -> T): T = try {
    block()
} catch (_: InvalidCursor) {
    throw invalidCursor()
}

private fun ApplicationCall.feed(id: String, title: String, path: String, req: PageRequest, page: Page<Pub>) = Feed(
    id = id,
    title = title,
    navigation = emptyList(),
    publications = page.items.map { it.dto(full = false) },
    page = pageInfo(path, req, page),
)

private fun navFeed(id: String, title: String, nav: List<NavLink>) = Feed(id, title, nav, emptyList(), PageInfo(nav.size, null, nav.size))

/**
 * Incremental lists (spec 4.2.1): `until` is fixed on the first page and carried by page.next, so every page of one
 * query covers the same window. A `since` older than the retained history gets 410.
 */
private data class Window(val since: Long?, val until: Long)

private fun ApplicationCall.window(s: Services, req: PageRequest): Window {
    val since = request.queryParameters["since"]?.takeIf { it.isNotEmpty() }?.let {
        parseTime(it) ?: throw badRequest("Parâmetro since não é uma data RFC 3339.")
    }
    val until = if (req.after != null) {
        request.queryParameters["until"]?.let(::parseTime) ?: throw invalidCursor()
    } else s.db.tx { ServerClock.until() }
    if (since != null && since < s.changes.horizon()) {
        throw ProblemException(
            HttpStatusCode.Gone, "since-too-old", "Histórico descartado",
            "O servidor não guarda mais mudanças dessa época. Faça a sincronização completa (sem since).",
        )
    }
    return Window(since, until)
}

private fun ApplicationCall.multi(name: String) = request.queryParameters.getAll(name).orEmpty().filter { it.isNotBlank() }

fun Route.wellKnown(s: Services) {
    get("/.well-known/pdsl") {
        call.respondJson(
            Discovery(
                pdsl = PROTOCOL_VERSION,
                name = s.accounts.serverName,
                api = call.baseUrl(s.config) + API_PATH,
                auth = AuthInfo(listOf("password"), s.accounts.registration),
                formats = MediaTypes.ALL,
                features = FEATURES,
                search = SearchInfo(SEARCH_FILTERS, SEARCH_SORTS),
                limits = Limits(Cursors.MAX_SIZE, AnnotationStore.NOTE_LIMIT, AnnotationStore.TEXT_LIMIT),
            ),
        )
    }
}

fun Route.api(s: Services) = route(API_PATH) {

    // ------------------------------------------------------------ accounts (3.1)

    post("/accounts") {
        val req = call.body(CreateAccountRequest.serializer())
        val username = req.username?.trim().orEmpty()
        val password = req.password.orEmpty()
        if (username.isEmpty() || password.isEmpty()) throw badRequest("Informe username e password.")
        when (s.accounts.registration) {
            Registration.CLOSED -> throw forbidden("O registro de contas está fechado neste servidor.")
            Registration.INVITE -> if (req.invite.isNullOrBlank()) throw forbidden("Este servidor exige um convite (campo invite).")
        }
        val invite = if (s.accounts.registration == Registration.INVITE) req.invite!!.trim() else null
        val user = try {
            withContext(Dispatchers.IO) { s.accounts.createUser(username, password, isAdmin = false, invite = invite) }
        } catch (e: IllegalArgumentException) {
            throw badRequest(e.message!!)
        } catch (e: IllegalStateException) {
            throw ProblemException(HttpStatusCode.Conflict, "username-taken", "Nome de usuário em uso", e.message)
        } catch (e: SecurityException) {
            throw forbidden(e.message!!)
        }
        call.respondJson(user.dto(), HttpStatusCode.Created)
    }

    // ------------------------------------------------------------ sessions (3.2, 3.3)

    post("/sessions") {
        val req = call.body(CreateSessionRequest.serializer())
        val username = req.username?.trim().orEmpty()
        val password = req.password.orEmpty()
        if (username.isEmpty() || password.isEmpty()) throw badRequest("Informe username e password.")
        val ipKey = "ip:" + call.request.origin.remoteHost
        val userKey = "user:" + username.lowercase()
        val wait = s.loginLimiter.retryAfter(ipKey, userKey)
        if (wait > 0) {
            throw ProblemException(
                HttpStatusCode.TooManyRequests, "too-many-requests", "Muitas tentativas",
                "Muitas tentativas de login. Tente de novo em $wait segundos.", headers = mapOf(HttpHeaders.RetryAfter to wait.toString()),
            )
        }
        val user = withContext(Dispatchers.IO) { s.accounts.checkPassword(username, password) }
        if (user == null) {
            s.loginLimiter.fail(ipKey, userKey)
            throw ProblemException(HttpStatusCode.Unauthorized, "invalid-credentials", "Credenciais inválidas", "Usuário ou senha incorretos.")
        }
        s.loginLimiter.success(userKey)
        val name = req.device?.name?.trim()?.take(100)?.ifEmpty { null } ?: "Dispositivo"
        val (token, session) = s.accounts.createSession(user, name, req.device?.client?.trim()?.take(100))
        call.respondJson(SessionCreated(token, session.deviceId, session.expiresAt?.let(::formatTime)), HttpStatusCode.Created)
    }

    get("/sessions") {
        val me = call.requireAuth(s)
        val list = s.accounts.sessions(me.user.id).map {
            DeviceDto(it.deviceId, it.name, it.client, formatTime(it.createdAt), formatTime(it.lastSeenAt), it.expiresAt?.let(::formatTime), it.deviceId == me.deviceId)
        }
        call.respondJson(DeviceList(list))
    }

    delete("/sessions/{deviceId}") {
        val me = call.requireAuth(s)
        val target = call.parameters["deviceId"]!!.let { if (it == "current") me.deviceId else it }
        if (!s.accounts.revokeSession(target, me.user.id)) throw notFound("Dispositivo inexistente.")
        s.events.closeDevice(target)
        call.respond(HttpStatusCode.NoContent)
    }

    // ------------------------------------------------------------ catalog (4)

    get("/catalog") {
        call.requireAuth(s)
        val nav = buildList {
            add(NavLink("Adicionados recentemente", "/catalog/recent"))
            add(NavLink("Continuar lendo", "/catalog/reading"))
            s.library.collections().forEach { add(NavLink(it.title, "/catalog/collections/${it.slug.encodeURLParameter()}", it.count)) }
            add(NavLink("Séries", "/catalog/series"))
            add(NavLink("Por autor", "/catalog/authors"))
        }
        call.respondJson(Feed("root", s.accounts.serverName, nav, emptyList(), PageInfo(nav.size, null, nav.size)))
    }

    get("/catalog/recent") {
        call.requireAuth(s)
        val req = call.pageRequest("/catalog/recent")
        val page = paged { s.library.recent(req) }
        call.respondJson(call.feed("recent", "Adicionados recentemente", "/catalog/recent", req, page))
    }

    get("/catalog/reading") {
        val me = call.requireAuth(s)
        val req = call.pageRequest("/catalog/reading")
        val page = paged { s.library.reading(me.user.id, req) }
        call.respondJson(call.feed("reading", "Continuar lendo", "/catalog/reading", req, page))
    }

    get("/catalog/collections/{slug}") {
        call.requireAuth(s)
        val c = s.library.collectionBySlug(call.parameters["slug"]!!) ?: throw notFound("Coleção inexistente.")
        val path = "/catalog/collections/${c.slug.encodeURLParameter()}"
        val req = call.pageRequest(path)
        val page = paged { s.library.inCollection(c.id, req) }
        call.respondJson(call.feed("collection:${c.slug}", c.title, path, req, page))
    }

    get("/catalog/authors") {
        call.requireAuth(s)
        val nav = s.library.authors().map { (name, n) -> NavLink(name, "/catalog/search?author=${name.encodeURLParameter()}&sort=series", n) }
        call.respondJson(navFeed("authors", "Por autor", nav))
    }

    get("/catalog/series") {
        call.requireAuth(s)
        val nav = s.library.allSeries().map { NavLink(it.name, "/series/${it.id}/publications", it.publicationCount) }
        call.respondJson(navFeed("series", "Séries", nav))
    }

    get("/catalog/search") {
        call.requireAuth(s)
        val q = call.request.queryParameters
        val sort = q["sort"]?.takeIf { it.isNotEmpty() }
        if (sort != null && sort !in SEARCH_SORTS) throw badRequest("sort desconhecido: $sort. Use ${SEARCH_SORTS.joinToString(", ")}.")
        val req = call.pageRequest("/catalog/search")
        val sq = SearchQuery(
            q = q["q"], authors = call.multi("author"), series = call.multi("series"), seriesIds = call.multi("seriesId"),
            languages = call.multi("language"), formats = call.multi("format"), identifiers = call.multi("identifier"), sort = sort,
        )
        val page = paged { withContext(Dispatchers.IO) { s.library.search(sq, req) } }
        val title = when {
            sq.authors.size == 1 && sq.q.isNullOrBlank() -> sq.authors.single()
            sq.series.size == 1 && sq.q.isNullOrBlank() -> sq.series.single()
            !sq.q.isNullOrBlank() -> "Busca: ${sq.q}"
            else -> "Busca"
        }
        call.respondJson(call.feed("search", title, "/catalog/search", req, page))
    }

    get("/catalog/changes") {
        call.requireAuth(s)
        val req = call.pageRequest("/catalog/changes")
        val w = call.window(s, req)
        val page = paged { s.changes.list(w.since, w.until, req) }
        val body = ChangeList(page.items, formatTime(w.until), call.pageInfo("/catalog/changes", req, page, mapOf("until" to formatTime(w.until))))
        call.respondText(omitNullsKeepPage(jsonOmitNulls.encodeToJsonElement(ChangeList.serializer(), body).jsonObject, body.page), ContentType.Application.Json)
    }

    get("/publications/{id}") {
        call.requireAuth(s)
        val pub = s.library.get(call.parameters["id"]!!) ?: throw notFound("Publicação inexistente.")
        call.respondJson(pub.dto(full = true))
    }

    get("/publications/{id}/cover") {
        call.requireAuth(s)
        val pub = s.library.get(call.parameters["id"]!!) ?: throw notFound("Publicação inexistente.")
        val thumb = call.request.queryParameters["size"] == "thumb"
        val f = s.library.coverFile(pub.id, thumb)
        if (!pub.hasCover || !f.exists()) throw notFound("Publicação sem capa.")
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respondFile(f)
    }

    // ------------------------------------------------------------ series (4.9)

    get("/series") {
        call.requireAuth(s)
        val q = call.request.queryParameters
        val sort = q["sort"]?.takeIf { it.isNotEmpty() }
        if (sort != null && sort !in listOf("name", "updated")) throw badRequest("sort desconhecido: $sort. Use name ou updated.")
        val req = call.pageRequest("/series")
        val page = paged { s.library.listSeries(q["q"], call.multi("identifier"), call.multi("language"), sort, req) }
        call.respondJson(SeriesList(page.items.map { it.dto() }, call.pageInfo("/series", req, page)))
    }

    get("/series/{id}") {
        call.requireAuth(s)
        val ser = s.library.series(call.parameters["id"]!!) ?: throw notFound("Série inexistente.")
        call.respondJson(ser.dto())
    }

    get("/series/{id}/publications") {
        call.requireAuth(s)
        val ser = s.library.series(call.parameters["id"]!!) ?: throw notFound("Série inexistente.")
        val path = "/series/${ser.id}/publications"
        val req = call.pageRequest(path)
        val page = paged { s.library.inSeries(ser.id, req) }
        call.respondJson(call.feed("series:${ser.id}", ser.name, path, req, page))
    }

    get("/series/{id}/cover") {
        call.requireAuth(s)
        val id = call.parameters["id"]!!
        s.library.series(id) ?: throw notFound("Série inexistente.")
        val f = s.library.seriesCover(id, call.request.queryParameters["size"] == "thumb") ?: throw notFound("Série sem capa.")
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respondFile(f)
    }

    // ------------------------------------------------------------ download (4.6)

    get("/files/{id}") {
        call.requireAuth(s)
        val f = s.library.file(call.parameters["id"]!!) ?: throw notFound("Arquivo inexistente.")
        val disk = s.library.fileOnDisk(f)
        if (!disk.exists()) throw notFound("Arquivo ausente no disco.")
        val content = LocalFileContent(disk, ContentType.parse(f.mediaType))
        content.versions = listOf(EntityTagVersion(f.sha256))
        call.response.header(HttpHeaders.ETag, "\"${f.sha256}\"")
        if (call.request.header(HttpHeaders.IfNoneMatch)?.split(',')?.any { it.trim().removePrefix("W/") == "\"${f.sha256}\"" } == true) {
            return@get call.respond(HttpStatusCode.NotModified)
        }
        val safeName = f.originalName.replace(Regex("[^\\p{L}\\p{N} ._()-]"), "_")
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$safeName\"")
        call.respond(content)
    }

    // ------------------------------------------------------------ progress (6)

    get("/progress") {
        val me = call.requireAuth(s)
        val req = call.pageRequest("/progress")
        val w = call.window(s, req)
        val page = paged { s.progress.list(me.user.id, w.since, w.until, req) }
        val deleted = if (w.since != null && req.after == null) s.progress.deletionsSince(me.user.id, w.since, w.until) else emptyList()
        call.respondJson(
            ProgressList(
                page.items.map { it.dto() }, deleted, formatTime(w.until),
                call.pageInfo("/progress", req, page, mapOf("until" to formatTime(w.until))),
            ),
        )
    }

    get("/progress/{pubId}") {
        val me = call.requireAuth(s)
        val rec = s.progress.get(me.user.id, call.parameters["pubId"]!!) ?: throw notFound("Sem progresso para esta publicação.")
        call.respondJson(rec.dto())
    }

    put("/progress/{pubId}") {
        val me = call.requireAuth(s)
        val pubId = call.parameters["pubId"]!!
        val req = call.body(PutProgressRequest.serializer())
        val pub = s.library.get(pubId) ?: throw notFound("Publicação inexistente.")
        val fileId = req.fileId ?: throw badRequest("Campo fileId obrigatório.")
        if (pub.files.none { it.id == fileId }) throw badRequest("fileId não pertence a esta publicação.")
        val locator = req.locator ?: throw badRequest("Campo locator obrigatório.")
        validateLocator(locator)
        val readAtRaw = parseTime(req.readAt ?: throw badRequest("Campo readAt obrigatório.")) ?: throw badRequest("readAt não é uma data RFC 3339.")
        val now = nowMs()
        // Spec 6.4 rule 3: a clock more than 5 minutes ahead must not lock the position.
        val readAt = if (readAtRaw > now + 5 * 60_000) now else readAtRaw
        when (val r = s.progress.put(me.user.id, pubId, fileId, req.fileSha256, locator, readAt, me.deviceId)) {
            is PutResult.Saved -> {
                s.events.progressUpdated(me.user.id, r.progress)
                call.respondJson(r.progress.dto())
            }
            is PutResult.Stale -> throw ProblemException(
                HttpStatusCode.Conflict, "stale-progress", "Existe uma posição mais recente",
                "Outro dispositivo salvou uma posição depois desta.",
                extra = mapOf("current" to json.encodeToJsonElement(ProgressDto.serializer(), r.current.dto())),
            )
        }
    }

    delete("/progress/{pubId}") {
        val me = call.requireAuth(s)
        val pubId = call.parameters["pubId"]!!
        val deletedAt = s.progress.delete(me.user.id, pubId, me.deviceId) ?: throw notFound("Sem progresso para esta publicação.")
        s.events.progressDeleted(me.user.id, pubId, me.deviceId, deletedAt)
        call.respond(HttpStatusCode.NoContent)
    }

    // ------------------------------------------------------------ annotations (7)

    put("/annotations/{id}") {
        val me = call.requireAuth(s)
        val id = call.parameters["id"]!!
        val raw = try {
            json.parseToJsonElement(call.receiveText()) as? JsonObject ?: throw badRequest("O corpo deve ser um objeto JSON.")
        } catch (e: ProblemException) {
            throw e
        } catch (e: Exception) {
            throw badRequest("JSON inválido: ${e.message?.lineSequence()?.firstOrNull()}")
        }
        val pubId = (raw["publicationId"] as? JsonPrimitive)?.contentOrNull
        val existing = s.annotations.get(me.user.id, id)
        val pub = pubId?.let { s.library.get(it) }
        var body = AnnotationStore.normalize(id, raw, pub?.let { p -> { fileId: String -> p.files.any { it.id == fileId } } })
        if (existing != null && existing.publicationId != pubId) throw badRequest("publicationId não pode mudar depois de criada.")
        if (pub == null && existing == null) throw notFound("Publicação inexistente.")
        val now = nowMs()
        var updatedAt = parseTime((body["updatedAt"] as JsonPrimitive).content)!!
        if (updatedAt > now + 5 * 60_000) {
            updatedAt = now
            body = JsonObject(body + ("updatedAt" to JsonPrimitive(formatTime(now))))
        }
        when (val r = s.annotations.put(me.user.id, id, body, updatedAt, me.deviceId)) {
            is AnnotationStore.PutResult.Created -> {
                s.events.annotationUpdated(me.user.id, r.rec)
                call.respondText(r.rec.dto().toString(), ContentType.Application.Json, HttpStatusCode.Created)
            }
            is AnnotationStore.PutResult.Updated -> {
                s.events.annotationUpdated(me.user.id, r.rec)
                call.respondText(r.rec.dto().toString(), ContentType.Application.Json)
            }
            is AnnotationStore.PutResult.Unchanged -> call.respondText(r.rec.dto().toString(), ContentType.Application.Json)
            is AnnotationStore.PutResult.Stale -> throw ProblemException(
                HttpStatusCode.Conflict, "stale-annotation", "Existe uma versão mais recente",
                "Outro dispositivo alterou esta anotação depois desta versão.",
                extra = mapOf("current" to r.current.dto()),
            )
        }
    }

    get("/annotations/{id}") {
        val me = call.requireAuth(s)
        val rec = s.annotations.get(me.user.id, call.parameters["id"]!!) ?: throw notFound("Anotação inexistente.")
        call.respondText(rec.dto().toString(), ContentType.Application.Json)
    }

    get("/annotations") {
        val me = call.requireAuth(s)
        val req = call.pageRequest("/annotations")
        val w = call.window(s, req)
        val pubId = call.request.queryParameters["publicationId"]?.takeIf { it.isNotEmpty() }
        val readingOrder = pubId != null && w.since == null
        val page = paged { s.annotations.list(me.user.id, pubId, w.since, w.until, req) }
        val body = AnnotationList(
            page.items.map { it.dto() },
            if (readingOrder) null else formatTime(w.until),
            call.pageInfo("/annotations", req, page, if (readingOrder) emptyMap() else mapOf("until" to formatTime(w.until))),
        )
        call.respondText(omitNullsKeepPage(jsonOmitNulls.encodeToJsonElement(AnnotationList.serializer(), body).jsonObject, body.page), ContentType.Application.Json)
    }

    // ------------------------------------------------------------ events (8)

    webSocket("/events") {
        val headerToken = call.bearer()
        var principal = headerToken?.let { s.accounts.authenticate(it) }
        if (headerToken != null && principal == null) {
            close(CloseReason(EventHub.UNAUTHORIZED, "token inválido"))
            return@webSocket
        }
        var requestedTopics: List<String>? = null
        if (principal == null) {
            val first = withTimeoutOrNull(10_000) { incoming.receiveCatching().getOrNull() }
            val auth = (first as? Frame.Text)?.let { frame ->
                runCatching { json.parseToJsonElement(frame.readText()).jsonObject }.getOrNull()?.takeIf {
                    it["type"]?.jsonPrimitive?.contentOrNull == "auth"
                }
            }
            principal = auth?.get("token")?.jsonPrimitive?.contentOrNull?.let { s.accounts.authenticate(it) }
            if (principal == null) {
                close(CloseReason(EventHub.UNAUTHORIZED, "não autenticado"))
                return@webSocket
            }
            requestedTopics = topicsOf(auth!!["topics"])
        }
        val conn = s.events.register(principal.user.id, principal.deviceId, this)
        requestedTopics?.let { conn.topics = it.toSet() }
        try {
            send(Frame.Text(EventHub.readyMessage(conn).toString()))
            for (frame in incoming) {
                val msg = (frame as? Frame.Text)?.let { runCatching { json.parseToJsonElement(it.readText()).jsonObject }.getOrNull() } ?: continue
                when (msg["type"]?.jsonPrimitive?.contentOrNull) {
                    "subscribe" -> {
                        conn.topics = topicsOf(msg["topics"])?.toSet() ?: emptySet()
                        send(Frame.Text(EventHub.readyMessage(conn).toString()))
                    }
                    else -> {} // auth repeated or unknown: ignored (spec 8.9)
                }
            }
        } finally {
            s.events.unregister(conn)
        }
    }
}

/** Objects encoded without nulls still need `page.next: null` (spec 4.2). */
private fun omitNullsKeepPage(obj: JsonObject, page: PageInfo): String =
    JsonObject(obj + ("page" to json.encodeToJsonElement(PageInfo.serializer(), page))).toString()

/** Known topics from a JSON array; unknown ones are dropped (spec 8.3). Null when the field is absent. */
private fun topicsOf(el: kotlinx.serialization.json.JsonElement?): List<String>? {
    val arr = el as? JsonArray ?: return null
    return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it in EventHub.ALL_TOPICS }.distinct()
}

fun validateLocator(loc: JsonObject) {
    fun num(key: String) = (loc[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
    fun int(key: String) = (loc[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    val type = (loc["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw badRequest("locator.type obrigatório.")
    val progression = num("progression") ?: throw badRequest("locator.progression obrigatório.")
    if (progression !in 0.0..1.0) throw badRequest("locator.progression deve estar entre 0 e 1.")
    when (type) {
        "page" -> {
            val page = int("page") ?: throw badRequest("locator.page obrigatório.")
            val pages = int("pages") ?: throw badRequest("locator.pages obrigatório.")
            if (page < 1 || pages < 1) throw badRequest("locator.page e locator.pages começam em 1.")
            num("pageProgression")?.let { if (it !in 0.0..1.0) throw badRequest("locator.pageProgression deve estar entre 0 e 1.") }
        }
        "epub" -> {
            (loc["href"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() } ?: throw badRequest("locator.href obrigatório.")
            val cp = num("chapterProgression") ?: throw badRequest("locator.chapterProgression obrigatório.")
            if (cp !in 0.0..1.0) throw badRequest("locator.chapterProgression deve estar entre 0 e 1.")
        }
        else -> throw badRequest("locator.type deve ser epub ou page.")
    }
}

