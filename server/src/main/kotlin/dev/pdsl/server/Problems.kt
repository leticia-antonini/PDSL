package dev.pdsl.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val PROBLEM_BASE = "https://pdsl.dev/errors/"

val ProblemJson: ContentType = ContentType("application", "problem+json")

/** An RFC 9457 problem, thrown from handlers and rendered by StatusPages (spec 8). */
class ProblemException(
    val status: HttpStatusCode,
    val slug: String,
    val title: String,
    val detail: String? = null,
    val extra: Map<String, JsonElement> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
) : RuntimeException(title)

fun badRequest(detail: String) = ProblemException(HttpStatusCode.BadRequest, "invalid-request", "Requisição inválida", detail)
fun unauthorized(detail: String = "Token ausente, inválido ou revogado.") =
    ProblemException(HttpStatusCode.Unauthorized, "unauthorized", "Não autenticado", detail, headers = mapOf("WWW-Authenticate" to "Bearer"))
fun forbidden(detail: String) = ProblemException(HttpStatusCode.Forbidden, "forbidden", "Sem permissão", detail)
fun notFound(detail: String) = ProblemException(HttpStatusCode.NotFound, "not-found", "Não encontrado", detail)

suspend fun ApplicationCall.respondProblem(p: ProblemException) {
    p.headers.forEach { (k, v) -> response.header(k, v) }
    val body = buildJsonObject {
        put("type", PROBLEM_BASE + p.slug)
        put("title", p.title)
        put("status", p.status.value)
        p.detail?.let { put("detail", it) }
        p.extra.forEach { (k, v) -> put(k, v) }
    }
    respondText(body.toString(), ProblemJson, p.status)
}

suspend fun ApplicationCall.respondProblem(status: HttpStatusCode, slug: String, title: String, detail: String? = null) =
    respondProblem(ProblemException(status, slug, title, detail))

