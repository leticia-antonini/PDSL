package dev.pdsl.reader

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import dev.pdsl.reader.data.AnnotationManager
import dev.pdsl.reader.data.CatalogNotifier
import dev.pdsl.reader.data.DeviceInfo
import dev.pdsl.reader.data.ServerEvent
import dev.pdsl.reader.notify.NotificationSettings
import dev.pdsl.reader.notify.Notifications
import dev.pdsl.reader.data.DownloadManager
import dev.pdsl.reader.data.EventsClient
import dev.pdsl.reader.data.LocalStore
import dev.pdsl.reader.data.PdslApi
import dev.pdsl.reader.data.SessionStore
import dev.pdsl.reader.data.SyncManager
import dev.pdsl.reader.reader.ReaderRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class PdslApp : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        registerActivityLifecycleCallbacks(ForegroundTracker(container))
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { container.okHttp })) }
            .build()
}

/** Injeção de dependências manual: um objeto de cada serviço para o app todo. */
class AppContainer(val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val json = Json {
        ignoreUnknownKeys = true      // campos desconhecidos devem ser ignorados (SPEC 1.4)
        coerceInputValues = true      // ex.: readingDirection desconhecido vira "ltr"
        explicitNulls = false
        encodeDefaults = false
        isLenient = true
    }

    val sessions = SessionStore(app)

    /** Um único OkHttp para API, capas (Coil), downloads e WebSocket. Coloca o token de quem está logado. */
    val okHttp: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val session = sessions.current
            val sameServer = session != null &&
                runCatching { java.net.URI(session.api).host }.getOrNull() == request.url.host
            if (session != null && sameServer && request.header("Authorization") == null) {
                chain.proceed(request.newBuilder().header("Authorization", "Bearer ${session.token}").build())
            } else {
                chain.proceed(request)
            }
        }
        .build()

    val http = HttpClient(OkHttp) {
        engine { preconfigured = okHttp }
        expectSuccess = false
        install(ContentNegotiation) { json(this@AppContainer.json) }
        install(WebSockets)
    }

    val api = PdslApi(http, json, apiBase = { sessions.current?.api })
    val store = LocalStore(File(app.filesDir, "state.json"), json)
    val events = EventsClient(http, json, sessions, scope, onUnauthorized = { signOutLocally() })
    val sync = SyncManager(api, store, sessions, events, scope)
    val annotations = AnnotationManager(api, store, { sessions.current }, events.events, scope, clock = { sync.now() })
    val notificationSettings = NotificationSettings(app)
    val notifications = Notifications(app)
    val catalogNotifier = CatalogNotifier(
        api, store, session = { sessions.current },
        prefs = { notificationSettings.value.value },
        post = { notifications.post(it) },
    )
    val downloads = DownloadManager(File(app.filesDir, "books"), okHttp, api, store, scope)
    val readers = ReaderRepository(app, this)

    val deviceInfo: DeviceInfo
        get() = DeviceInfo(
            name = listOf(Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, Build.MODEL).distinct().joinToString(" "),
            client = "PDSL Leitor Android/${BuildConfigVersion.NAME}",
        )

    init {
        scope.launch { api.unauthorized.collect { signOutLocally() } }
        scope.launch {
            events.events.collect { event ->
                if (event is ServerEvent.CatalogChanged) runCatching { catalogNotifier.onLive(event.change) }
            }
        }
        scope.launch {
            // Liga, desliga ou muda o intervalo da tarefa periódica quando o usuário mexe nas opções.
            notificationSettings.value.collect { scheduleCatalogWork() }
        }
    }

    fun scheduleCatalogWork() {
        val session = sessions.current
        notifications.schedule(session != null && session.hasCatalogEvents, notificationSettings.value.value)
    }

    fun onForeground() {
        if (sessions.current == null) return
        events.start()
        scope.launch {
            refreshDiscovery()
            scheduleCatalogWork()
            sync.syncAll()
            annotations.syncAll()
            // Marca o ponto de partida das notificações na primeira vez (SPEC 8.7).
            runCatching { catalogNotifier.poll() }
        }
    }

    /**
     * Relê `/.well-known/pdsl` a cada vez que o app abre: o servidor pode ter sido
     * atualizado (ex.: da 0.1 para a 0.2) e ganhado capacidades novas.
     */
    private suspend fun refreshDiscovery() {
        val session = sessions.current ?: return
        val discovery = runCatching { api.discover(session.serverUrl).second }.getOrNull() ?: return
        val updated = session.withDiscovery(discovery).copy(api = session.api)
        if (updated == session || sessions.current?.token != session.token) return
        sessions.save(updated)
        if (EventsClient.topicsFor(updated) != EventsClient.topicsFor(session)) {
            events.stop()
            events.start()
        }
        scheduleCatalogWork()
    }

    fun onBackground() {
        // Economiza bateria: o WebSocket pode ficar fechado em segundo plano (SPEC 6.8).
        events.stop()
        scope.launch { sync.pushAllDirty() }
    }

    /** Sessão revogada ou logout: apaga token, posições e downloads deste aparelho. */
    fun signOutLocally() {
        events.stop()
        notifications.schedule(false, notificationSettings.value.value)
        sessions.clear()
        downloads.deleteAll()
        store.clear()
        readers.clear()
    }
}

private object BuildConfigVersion {
    const val NAME = "0.2.0"
}

/** Conta atividades visíveis para saber quando o app vai para segundo plano. */
private class ForegroundTracker(private val container: AppContainer) : Application.ActivityLifecycleCallbacks {
    private var started = 0
    override fun onActivityStarted(activity: Activity) {
        if (started++ == 0) container.onForeground()
    }
    override fun onActivityStopped(activity: Activity) {
        if (--started == 0) container.onBackground()
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

val android.content.Context.container: AppContainer
    get() = (applicationContext as PdslApp).container
