package dev.pdsl.server

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import kotlin.time.Duration.Companion.seconds

private val log = LoggerFactory.getLogger("dev.pdsl.server")

fun main() {
    System.setProperty("java.awt.headless", "true")
    val config = try {
        Config.fromEnv()
    } catch (e: IllegalArgumentException) {
        System.err.println("Configuração inválida: ${e.message}")
        kotlin.system.exitProcess(2)
    }
    config.publicUrl?.let { log.info("Endereço público: {}", it) }
    val services = createServices(config)
    services.changes.start()
    log.info("PDSL {} — dados em {}", PROTOCOL_VERSION, config.dataDir.absolutePath)
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") { pdslModule(services) }.start(wait = true)
}

fun createServices(config: Config): Services {
    val db = Db(config.dbFile)
    val accounts = Accounts(db, config)
    bootstrapAdmin(accounts, config)
    val library = Library(db, config)
    val events = EventHub()
    val changes = CatalogChanges(db, library, events)
    library.listener = changes
    return Services(config, db, accounts, library, ProgressStore(db), events, AnnotationStore(db), changes)
}

/** Creates the first admin from PDSL_ADMIN_USERNAME/PDSL_ADMIN_PASSWORD when the database has no users. */
private fun bootstrapAdmin(accounts: Accounts, config: Config) {
    if (accounts.userCount() > 0) return
    val password = config.adminPassword
    if (password == null) {
        log.info("Nenhum usuário ainda. Abra /admin no navegador para criar a conta de administrador.")
        return
    }
    val user = accounts.createUser(config.adminUsername ?: "admin", password, isAdmin = true)
    log.info("Administrador '{}' criado a partir das variáveis de ambiente.", user.username)
}

fun Application.pdslModule(s: Services) {
    if (s.config.trustProxy) install(XForwardedHeaders)
    install(AutoHeadResponse)
    install(PartialContent)
    install(CallLogging) {
        level = Level.INFO
        filter { it.request.path() != "/health" }
    }
    install(WebSockets) {
        pingPeriod = 30.seconds
        timeout = 90.seconds
    }
    install(CORS) {
        // API uses bearer tokens, never cookies, so any origin is safe (lets web readers talk to the server).
        anyHost()
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Range)
        exposeHeader(HttpHeaders.ContentRange)
        exposeHeader(HttpHeaders.ETag)
        exposeHeader(HttpHeaders.RetryAfter)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
    }
    install(StatusPages) {
        exception<ProblemException> { call, e -> call.respondProblem(e) }
        exception<Throwable> { call, e ->
            log.error("Erro em ${call.request.path()}", e)
            if (call.request.path().startsWith(API_PATH)) {
                call.respondProblem(HttpStatusCode.InternalServerError, "internal", "Erro interno", e.message)
            } else {
                call.respondText("Erro interno: ${e.message}", status = HttpStatusCode.InternalServerError)
            }
        }
        status(HttpStatusCode.NotFound, HttpStatusCode.MethodNotAllowed) { call, status ->
            if (call.request.path().startsWith(API_PATH)) {
                call.respondProblem(status, if (status == HttpStatusCode.NotFound) "not-found" else "method-not-allowed", status.description)
            } else {
                call.respondText("${status.value} ${status.description}", status = status)
            }
        }
    }
    routing {
        wellKnown(s)
        api(s)
        admin(s)
    }
}
