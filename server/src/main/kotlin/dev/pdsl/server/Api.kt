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
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64

const val API_PATH = "/api/v0"
const val PROTOCOL_VERSION = "0.1"

/** Everything the routes need. */
class Services(
    val config: Config,
    val db: Db,
    val accounts: Accounts,
    val library: Library,
    val progress: ProgressStore,
    val events: EventHub,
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

// ---- pagination (spec 4.2): opaque cursor = base64url("o:<offset>")

private data class Paging(val offset: Int, val size: Int)

private fun ApplicationCall.paging(): Paging {
    val size = (request.queryParameters["size"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
    val offset = request.queryParameters["cursor"]?.let { c ->
        runCatching { String(Base64.getUrlDecoder().decode(c)).removePrefix("o:").toInt() }.getOrNull()
            ?: throw badRequest("Cursor inválido.")
    } ?: 0
    return Paging(offset.coerceAtLeast(0), size)
}

private fun cursor(offset: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString("o:$offset".toByteArray())

/** Builds page.next keeping the current query parameters (except cursor). */
private fun ApplicationCall.nextHref(path: String, p: Paging, hasMore: Boolean): String? {
    if (!hasMore) return null
    val params = request.queryParameters.entries()
        .filter { it.key != "cursor" && it.key != "size" }
        .flatMap { e -> e.value.map { e.key to it } } + listOf("cursor" to cursor(p.offset + p.size), "size" to p.size.toString())
    return path + "?" + params.joinToString("&") { (k, v) -> k.encodeURLParameter() + "=" + v.encodeURLParameter() }
}

private fun ApplicationCall.feed(id: String, title: String, path: String, p: Paging, rows: List<Pub>, nav: List<NavLink> = emptyList()) = Feed(
    id = id,
    title = title,
    navigation = nav,
    publications = rows.take(p.size).map { it.dto(full = false) },
    page = PageInfo(p.size, nextHref(path, p, rows.size > p.size)),
)

private fun navFeed(id: String, title: String, nav: List<NavLink>) = Feed(id, title, nav, emptyList(), PageInfo(nav.size, null))

fun Route.wellKnown(s: Services) {
    get("/.well-known/pdsl") {
        call.respondJson(
            Discovery(
                pdsl = PROTOCOL_VERSION,
                name = s.accounts.serverName,
                api = call.baseUrl(s.config) + API_PATH,
                auth = AuthInfo(listOf("password"), s.accounts.registration),
                formats = MediaTypes.ALL,
                features = listOf("search", "progress", "events"),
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
            add(NavLink("Por autor", "/catalog/authors"))
            add(NavLink("Por série", "/catalog/series"))
        }
        call.respondJson(Feed("root", s.accounts.serverName, nav, emptyList(), PageInfo(50, null)))
    }

    get("/catalog/recent") {
        call.requireAuth(s)
        val p = call.paging()
        call.respondJson(call.feed("recent", "Adicionados recentemente", "/catalog/recent", p, s.library.recent(p.offset, p.size)))
    }

    get("/catalog/reading") {
        val me = call.requireAuth(s)
        val p = call.paging()
        call.respondJson(call.feed("reading", "Continuar lendo", "/catalog/reading", p, s.library.reading(me.user.id, p.offset, p.size)))
    }

    get("/catalog/collections/{slug}") {
        call.requireAuth(s)
        val c = s.library.collectionBySlug(call.parameters["slug"]!!) ?: throw notFound("Coleção inexistente.")
        val p = call.paging()
        val path = "/catalog/collections/${c.slug.encodeURLParameter()}"
        call.respondJson(call.feed("collection:${c.slug}", c.title, path, p, s.library.inCollection(c.id, p.offset, p.size)))
    }

    get("/catalog/authors") {
        call.requireAuth(s)
        val nav = s.library.authors().map { (name, n) -> NavLink(name, "/catalog/search?author=${name.encodeURLParameter()}", n) }
        call.respondJson(navFeed("authors", "Por autor", nav))
    }

    get("/catalog/series") {
        call.requireAuth(s)
        val nav = s.library.series().map { (name, n) -> NavLink(name, "/catalog/search?series=${name.encodeURLParameter()}", n) }
        call.respondJson(navFeed("series", "Por série", nav))
    }

    get("/catalog/search") {
        call.requireAuth(s)
        val q = call.request.queryParameters
        val p = call.paging()
        val rows = s.library.search(q["q"], q["author"], q["series"], q["language"], q["format"], p.offset, p.size)
        val title = when {
            !q["author"].isNullOrBlank() -> q["author"]!!
            !q["series"].isNullOrBlank() -> q["series"]!!
            else -> "Busca: ${q["q"].orEmpty()}"
        }
        call.respondJson(call.feed("search", title, "/catalog/search", p, rows))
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
        val sinceText = call.request.queryParameters["since"]
        val since = sinceText?.let { parseTime(it) ?: throw badRequest("Parâmetro since não é uma data RFC 3339.") }
        val p = call.paging()
        val rows = s.progress.since(me.user.id, since, p.offset, p.size)
        val deleted = if (p.offset == 0) s.progress.deletionsSince(me.user.id, since) else emptyList()
        call.respondJson(ProgressList(rows.take(p.size).map { it.dto() }, deleted, PageInfo(p.size, call.nextHref("/progress", p, rows.size > p.size))))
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
        val received = nowMs()
        // Spec 6.4 rule 3: a clock more than 5 minutes ahead must not lock the position.
        val readAt = if (readAtRaw > received + 5 * 60_000) received else readAtRaw
        when (val r = s.progress.put(me.user.id, pubId, fileId, req.fileSha256, locator, readAt, me.deviceId, received)) {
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
        if (!s.progress.delete(me.user.id, pubId, me.deviceId)) throw notFound("Sem progresso para esta publicação.")
        s.events.progressDeleted(me.user.id, pubId, me.deviceId)
        call.respond(HttpStatusCode.NoContent)
    }

    // ------------------------------------------------------------ events (6.8)

    webSocket("/events") {
        val headerToken = call.bearer()
        var principal = headerToken?.let { s.accounts.authenticate(it) }
        if (headerToken != null && principal == null) {
            close(CloseReason(EventHub.UNAUTHORIZED, "token inválido"))
            return@webSocket
        }
        if (principal == null) {
            val first = withTimeoutOrNull(10_000) { incoming.receiveCatching().getOrNull() }
            val token = (first as? Frame.Text)?.let { frame ->
                runCatching {
                    val obj = json.parseToJsonElement(frame.readText()).jsonObject
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "auth") obj["token"]?.jsonPrimitive?.contentOrNull else null
                }.getOrNull()
            }
            principal = token?.let { s.accounts.authenticate(it) }
            if (principal == null) {
                close(CloseReason(EventHub.UNAUTHORIZED, "não autenticado"))
                return@webSocket
            }
        }
        val handle = s.events.register(principal.user.id, principal.deviceId, this)
        try {
            send(
                Frame.Text(
                    buildJsonObject {
                        put("type", "ready")
                        put("deviceId", principal.deviceId)
                        put("serverTime", formatTime(nowMs()))
                    }.toString(),
                ),
            )
            // The channel is notify-only; client messages (other than a redundant auth) are ignored.
            incoming.consumeEach { }
        } finally {
            s.events.unregister(handle)
        }
    }
}

private fun validateLocator(loc: JsonObject) {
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

