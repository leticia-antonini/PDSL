package dev.pdsl.server

import io.ktor.http.Cookie
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.http.Parameters
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.html.*
import java.io.File

const val ADMIN_COOKIE = "pdsl_admin"

class AdminContext(val session: Accounts.AdminSession, val sessionId: String)

/** Form data of a POST, url-encoded or multipart. Uploaded files are stored in temp files. */
class FormData(val fields: Map<String, List<String>>, val files: List<Pair<File, String>>, val fileFields: Map<String, List<Pair<File, String>>>) {
    operator fun get(name: String): String? = fields[name]?.firstOrNull()
    fun all(name: String): List<String> = fields[name].orEmpty()
    fun checked(name: String) = get(name) in setOf("on", "1", "true")
    fun cleanup() = files.forEach { it.first.delete() }
}

suspend fun ApplicationCall.readForm(tmpDir: File): FormData {
    val ct = request.headers["Content-Type"].orEmpty()
    if (!ct.startsWith("multipart/", ignoreCase = true)) {
        val p: Parameters = receiveParameters()
        return FormData(p.entries().associate { it.key to it.value }, emptyList(), emptyMap())
    }
    tmpDir.mkdirs()
    val fields = HashMap<String, MutableList<String>>()
    val files = ArrayList<Pair<File, String>>()
    val byField = HashMap<String, MutableList<Pair<File, String>>>()
    try {
        receiveMultipart(formFieldLimit = Long.MAX_VALUE).forEachPart { part ->
            try {
                when (part) {
                    is PartData.FormItem -> fields.getOrPut(part.name ?: "") { mutableListOf() } += part.value
                    is PartData.FileItem -> {
                        val name = part.originalFileName?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
                        if (name.isNotEmpty()) {
                            val tmp = File.createTempFile("upload-", ".tmp", tmpDir)
                            withContext(Dispatchers.IO) {
                                part.provider().toInputStream().use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 16) } }
                            }
                            if (tmp.length() == 0L) tmp.delete() else {
                                files += tmp to name
                                byField.getOrPut(part.name ?: "") { mutableListOf() } += tmp to name
                            }
                        }
                    }
                    else -> {}
                }
            } finally {
                part.dispose()
            }
        }
    } catch (e: Exception) {
        files.forEach { it.first.delete() }
        throw e
    }
    return FormData(fields, files, byField)
}

fun ApplicationCall.isHttps() = request.origin.scheme == "https"

fun adminCookie(value: String, secure: Boolean, maxAge: Int) = Cookie(
    name = ADMIN_COOKIE,
    value = value,
    path = "/admin",
    httpOnly = true,
    secure = secure,
    maxAge = maxAge,
    extensions = mapOf("SameSite" to "Strict"),
)

suspend fun ApplicationCall.redirectWith(path: String, ok: String? = null, err: String? = null) {
    val q = buildList {
        ok?.let { add("ok=" + it.encodeURLParameter()) }
        err?.let { add("err=" + it.encodeURLParameter()) }
    }
    respondRedirect(if (q.isEmpty()) path else path + (if ('?' in path) "&" else "?") + q.joinToString("&"))
}

private const val CSS = """
:root{--bg:#f6f5f2;--card:#fff;--ink:#1d1d1f;--muted:#6b6b70;--line:#e3e1dc;--accent:#2f5d50;--accent-ink:#fff;--danger:#a03a2c;--ok:#2f6d3a}
@media (prefers-color-scheme:dark){:root{--bg:#161716;--card:#202220;--ink:#ecebe8;--muted:#a3a29d;--line:#34362f;--accent:#7fb7a3;--accent-ink:#0e1a15;--danger:#e2806f;--ok:#8bc995}}
*{box-sizing:border-box}body{margin:0;font:15px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;background:var(--bg);color:var(--ink)}
header{background:var(--card);border-bottom:1px solid var(--line)}header .in{max-width:1100px;margin:0 auto;padding:10px 20px;display:flex;gap:18px;align-items:center;flex-wrap:wrap}
header .brand{font-weight:700;margin-right:12px}header nav a{color:var(--muted);text-decoration:none;padding:6px 2px}header nav a.on{color:var(--ink);border-bottom:2px solid var(--accent)}
header nav{display:flex;gap:16px;flex-wrap:wrap;flex:1}header form{margin:0}
main{max-width:1100px;margin:0 auto;padding:24px 20px 60px}h1{font-size:24px;margin:0 0 16px}h2{font-size:18px;margin:28px 0 10px}
.card{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:18px;margin-bottom:16px}
table{width:100%;border-collapse:collapse}th,td{text-align:left;padding:8px 6px;border-bottom:1px solid var(--line);vertical-align:top}th{font-size:13px;color:var(--muted);font-weight:600}
label{display:block;font-size:13px;color:var(--muted);margin:10px 0 4px}input[type=text],input[type=password],input[type=number],input[type=search],select,textarea{width:100%;padding:8px 10px;border:1px solid var(--line);border-radius:6px;background:var(--bg);color:var(--ink);font:inherit}
::placeholder{color:var(--muted);opacity:.6}textarea{min-height:90px;font-family:ui-monospace,Menlo,monospace;font-size:13px}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:0 16px}
button,.btn{display:inline-block;padding:8px 14px;border-radius:6px;border:1px solid var(--accent);background:var(--accent);color:var(--accent-ink);font:inherit;cursor:pointer;text-decoration:none}
button.ghost,.btn.ghost{background:transparent;color:var(--ink);border-color:var(--line)}button.danger{background:transparent;color:var(--danger);border-color:var(--danger)}
.row{display:flex;gap:10px;align-items:center;flex-wrap:wrap}.muted{color:var(--muted)}.small{font-size:13px}
.flash{padding:10px 14px;border-radius:8px;margin-bottom:16px}.flash.ok{background:color-mix(in srgb,var(--ok) 15%,transparent);color:var(--ok)}.flash.err{background:color-mix(in srgb,var(--danger) 15%,transparent);color:var(--danger)}
.pubs{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:16px}.pub{text-decoration:none;color:inherit}.pub img,.pub .nocover{width:100%;aspect-ratio:2/3;object-fit:cover;border-radius:6px;border:1px solid var(--line);background:var(--card)}
.pub .nocover{display:flex;align-items:center;justify-content:center;color:var(--muted);font-size:13px}.pub .t{font-weight:600;margin-top:6px;line-height:1.3}.pub .a{font-size:13px;color:var(--muted)}
.tag{display:inline-block;font-size:12px;padding:1px 8px;border-radius:99px;border:1px solid var(--line);color:var(--muted);margin-right:4px}
.stats{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:16px}.stat .n{font-size:28px;font-weight:700}
code{background:var(--bg);padding:2px 6px;border-radius:4px;border:1px solid var(--line)}.login{max-width:380px;margin:80px auto}
form.inline{display:inline}details summary{cursor:pointer;color:var(--muted)}
"""

fun HTML.adminPage(title: String, ctx: AdminContext?, active: String, ok: String?, err: String?, content: MAIN.() -> Unit) {
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1")
        title("$title · PDSL")
        style { unsafe { +CSS } }
    }
    body {
        if (ctx != null) {
            header {
                div("in") {
                    span("brand") { +"PDSL" }
                    nav {
                        fun link(href: String, label: String, key: String) = a(href, classes = if (active == key) "on" else null) { +label }
                        link("/admin", "Início", "home")
                        link("/admin/publications", "Publicações", "pubs")
                        link("/admin/import", "Importar", "import")
                        link("/admin/series", "Séries", "series")
                        link("/admin/collections", "Coleções", "cols")
                        link("/admin/users", "Usuários", "users")
                        link("/admin/invites", "Convites", "invites")
                        link("/admin/settings", "Configurações", "settings")
                    }
                    form(action = "/admin/logout", method = FormMethod.post) {
                        csrf(ctx)
                        span("muted small") { +ctx.session.user.username; +" " }
                        button(classes = "ghost") { +"Sair" }
                    }
                }
            }
        }
        main {
            ok?.let { div("flash ok") { +it } }
            err?.let { div("flash err") { +it } }
            content()
        }
    }
}

fun FlowContent.csrf(ctx: AdminContext) = input(InputType.hidden, name = "csrf") { value = ctx.session.csrf }

suspend fun ApplicationCall.respondAdmin(title: String, ctx: AdminContext?, active: String, status: HttpStatusCode = HttpStatusCode.OK, content: MAIN.() -> Unit) {
    val ok = request.queryParameters["ok"]
    val err = request.queryParameters["err"]
    respondHtml(status) { adminPage(title, ctx, active, ok, err, content) }
}

fun FlowContent.textField(label: String, name: String, value: String?, type: InputType = InputType.text, placeholder: String? = null, required: Boolean = false) {
    label { htmlFor = name; +label }
    input(type, name = name) {
        id = name
        value?.let { this.value = it }
        placeholder?.let { this.placeholder = it }
        if (required) this.required = true
    }
}

fun FlowContent.selectField(label: String, name: String, value: String?, options: List<Pair<String, String>>) {
    label { htmlFor = name; +label }
    select {
        id = name
        this.name = name
        options.forEach { (v, l) -> option { this.value = v; if (v == value) selected = true; +l } }
    }
}

fun FlowContent.textArea(label: String, name: String, value: String?, hint: String? = null, rows: Int = 4) {
    label { htmlFor = name; +label }
    textArea(rows = rows.toString()) {
        id = name
        this.name = name
        +(value ?: "")
    }
    hint?.let { div("muted small") { +it } }
}

fun formatSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%.0f KB".format(bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

fun formatLocal(ms: Long?): String = ms?.let {
    java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(it))
} ?: "—"
