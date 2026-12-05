package dev.pdsl.reader.data

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.net.URI

class ApiException(val status: Int, val problem: Problem?, message: String) : Exception(message)

sealed interface PutResult {
    data class Saved(val progress: Progress) : PutResult
    /** O servidor já tinha uma posição igual ou mais recente (SPEC 6.4, regra 2). */
    data class Conflict(val current: Progress) : PutResult
}

/** Cliente HTTP dos endpoints do PDSL (SPEC 2 a 6). */
class PdslApi(
    private val http: HttpClient,
    private val json: Json,
    private val sessions: SessionStore,
) {
    private val _unauthorized = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Emite quando o servidor responde 401: o token foi revogado (SPEC 3.2). */
    val unauthorized: SharedFlow<Unit> = _unauthorized

    // ------------------------------------------------------------ Descoberta e contas

    /** Normaliza o endereço digitado e busca `/.well-known/pdsl`. */
    suspend fun discover(input: String): Pair<String, Discovery> {
        val serverUrl = normalizeServerUrl(input)
        val response = http.get("$serverUrl/.well-known/pdsl")
        if (!response.status.isSuccess()) throw response.toException()
        val discovery: Discovery = response.body()
        return serverUrl to discovery.copy(api = resolveApiUrl(serverUrl, discovery.api))
    }

    suspend fun createAccount(api: String, username: String, password: String, invite: String?) {
        val response = http.post("${api.trimEnd('/')}/accounts") {
            contentType(ContentType.Application.Json)
            setBody(CreateAccountRequest(username, password, invite?.takeIf { it.isNotBlank() }))
        }
        if (!response.status.isSuccess()) throw response.toException()
    }

    suspend fun login(api: String, username: String, password: String, device: DeviceInfo): SessionResponse {
        val response = http.post("${api.trimEnd('/')}/sessions") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(username, password, device))
        }
        if (!response.status.isSuccess()) throw response.toException()
        return response.body()
    }

    suspend fun devices(): List<DeviceSession> {
        val element: JsonElement = authed { get(url("/sessions")) }.ok().body()
        return listIn(element, "sessions", "devices", "items").map { json.decodeFromJsonElement(it) }
    }

    suspend fun revokeDevice(deviceId: String) {
        authed { delete(url("/sessions/$deviceId")) }.ok()
    }

    suspend fun logout() {
        authed { delete(url("/sessions/current")) }.ok()
    }

    // ------------------------------------------------------------ Catálogo

    suspend fun feed(href: String): Feed = authed { get(url(href)) }.ok().body()

    suspend fun search(query: String): Feed = authed {
        get(url("/catalog/search")) { parameter("q", query) }
    }.ok().body()

    suspend fun publication(id: String): Publication = authed { get(url("/publications/$id")) }.ok().body()

    // ------------------------------------------------------------ Progresso

    suspend fun getProgress(publicationId: String): Progress? {
        val response = authed { get(url("/progress/$publicationId")) }
        if (response.status == HttpStatusCode.NotFound) return null
        return response.ok().body()
    }

    suspend fun putProgress(publicationId: String, update: ProgressUpdate): PutResult {
        val response = authed {
            put(url("/progress/$publicationId")) {
                contentType(ContentType.Application.Json)
                setBody(update)
            }
        }
        if (response.status == HttpStatusCode.Conflict) {
            val problem = json.decodeFromString(Problem.serializer(), response.bodyAsText())
            val current = problem.current ?: throw ApiException(409, problem, "409 sem posição atual")
            return PutResult.Conflict(json.decodeFromJsonElement(Progress.serializer(), current))
        }
        return PutResult.Saved(response.ok().body())
    }

    suspend fun deleteProgress(publicationId: String) {
        val response = authed { delete(url("/progress/$publicationId")) }
        if (response.status != HttpStatusCode.NotFound) response.ok()
    }

    /** `GET /progress?since=…`, seguindo todas as páginas (SPEC 6.5). */
    suspend fun progressSince(since: String?): ProgressPage {
        val all = mutableListOf<Progress>()
        val deleted = mutableListOf<DeletedProgress>()
        var next: String? = "/progress" + (since?.let { "?since=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
        while (next != null) {
            val href = next
            val element: JsonElement = authed { get(url(href)) }.ok().body()
            if (element is JsonArray) {
                all += element.map { json.decodeFromJsonElement(Progress.serializer(), it) }
                next = null
            } else {
                val page = json.decodeFromJsonElement(ProgressPage.serializer(), element)
                all += page.progress
                deleted += page.deleted
                next = page.page?.next
            }
        }
        return ProgressPage(all, deleted)
    }

    // ------------------------------------------------------------ URLs

    /** Resolve um `href` do protocolo, relativo à URL base `api` (SPEC 2). */
    fun url(href: String): String = resolveHref(sessions.current?.api ?: error("Sem sessão"), href)

    private suspend fun authed(block: suspend HttpClient.() -> HttpResponse): HttpResponse {
        val response = http.block()
        if (response.status == HttpStatusCode.Unauthorized) _unauthorized.tryEmit(Unit)
        return response
    }

    private suspend fun HttpResponse.ok(): HttpResponse {
        if (!status.isSuccess()) throw toException()
        return this
    }

    private suspend fun HttpResponse.toException(): ApiException {
        val text = runCatching { bodyAsText() }.getOrDefault("")
        val problem = runCatching { json.decodeFromString(Problem.serializer(), text) }.getOrNull()
        val message = problem?.detail ?: problem?.title ?: when (status.value) {
            401 -> "Usuário ou senha incorretos, ou sessão expirada."
            403 -> "Sem permissão."
            404 -> "Não encontrado."
            429 -> "Muitas tentativas. Aguarde um pouco."
            else -> "Erro ${status.value} do servidor."
        }
        return ApiException(status.value, problem, message)
    }

    private fun listIn(element: JsonElement, vararg keys: String): List<JsonElement> = when (element) {
        is JsonArray -> element
        is JsonObject -> keys.firstNotNullOfOrNull { element[it] as? JsonArray } ?: emptyList()
        else -> emptyList()
    }

    companion object {
        fun normalizeServerUrl(input: String): String {
            var s = input.trim().trimEnd('/')
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
            return s
        }

        /**
         * O `api` da descoberta pode ser relativo ou apontar para `localhost` quando o servidor
         * roda em Docker sem saber o próprio endereço. Nesses casos usamos o endereço digitado.
         */
        fun resolveApiUrl(serverUrl: String, api: String): String {
            val server = URI(serverUrl)
            if (!api.startsWith("http://") && !api.startsWith("https://")) {
                return server.resolve(if (api.startsWith("/")) api else "/$api").toString().trimEnd('/')
            }
            val apiUri = URI(api)
            val local = apiUri.host in setOf("localhost", "127.0.0.1", "0.0.0.0", "::1")
            return if (local && apiUri.host != server.host) {
                URI(server.scheme, null, server.host, server.port, apiUri.path, null, null).toString().trimEnd('/')
            } else {
                api.trimEnd('/')
            }
        }

        fun resolveHref(api: String, href: String): String {
            if (href.startsWith("http://") || href.startsWith("https://")) return href
            val base = api.trimEnd('/')
            val apiUri = URI(base)
            val apiPath = apiUri.rawPath.orEmpty()
            val path = if (href.startsWith("/")) href else "/$href"
            // Aceita também hrefs que já trazem o caminho da API (ex.: "/api/v0/catalog").
            if (apiPath.isNotEmpty() && (path == apiPath || path.startsWith("$apiPath/"))) {
                val origin = base.removeSuffix(apiPath)
                return origin + path
            }
            return base + path
        }
    }
}

/** Header de autenticação, usado também no WebSocket (SPEC 6.8). */
fun HttpRequestBuilder.bearer(token: String) = header(HttpHeaders.Authorization, "Bearer $token")
