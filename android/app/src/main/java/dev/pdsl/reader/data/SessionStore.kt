package dev.pdsl.reader.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Conta conectada: servidor + token do dispositivo (SPEC 3.2). */
data class Session(
    val serverUrl: String,
    val api: String,
    val serverName: String?,
    val features: Set<String>,
    val username: String,
    val token: String,
    val deviceId: String,
    /** Versão do protocolo anunciada pelo servidor (ex.: "0.2"). */
    val pdslVersion: String? = null,
    val formats: List<String> = emptyList(),
    val searchFilters: Set<String> = emptySet(),
    val searchSorts: List<String> = emptyList(),
    val noteLimit: Int? = null,
    val textLimit: Int? = null,
) {
    val hasEvents get() = "events" in features
    val hasSearch get() = "search" in features
    val hasProgress get() = "progress" in features
    val hasAnnotations get() = "annotations" in features
    val hasSeries get() = "series" in features
    val hasCatalogEvents get() = "catalog-events" in features

    /** Atualiza o que veio da descoberta, mantendo conta e token. */
    fun withDiscovery(d: Discovery) = copy(
        serverName = d.name ?: serverName,
        features = d.features.toSet(),
        pdslVersion = d.pdsl,
        formats = d.formats,
        searchFilters = d.search?.filters?.toSet() ?: if ("search" in d.features) setOf("q") else emptySet(),
        searchSorts = d.search?.sort.orEmpty(),
        noteLimit = d.limits?.annotationNote,
        textLimit = d.limits?.annotationText,
    )
}

/**
 * Guarda a sessão em SharedPreferences privadas do app. Para a demonstração isso basta;
 * um app de produção deveria cifrar o token (ex.: com uma chave no Android Keystore).
 */
class SessionStore(context: Context) {
    private val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
    private val _session = MutableStateFlow(load())
    val session: StateFlow<Session?> = _session.asStateFlow()

    /** Último endereço digitado, para preencher a tela de conexão. */
    var lastServerUrl: String?
        get() = prefs.getString("lastServerUrl", null)
        set(value) = prefs.edit().putString("lastServerUrl", value).apply()

    val current: Session? get() = _session.value

    fun save(session: Session) {
        prefs.edit()
            .putString("serverUrl", session.serverUrl)
            .putString("api", session.api)
            .putString("serverName", session.serverName)
            .putStringSet("features", session.features)
            .putString("username", session.username)
            .putString("token", session.token)
            .putString("deviceId", session.deviceId)
            .putString("pdslVersion", session.pdslVersion)
            .putString("formats", session.formats.joinToString("\n"))
            .putStringSet("searchFilters", session.searchFilters)
            .putString("searchSorts", session.searchSorts.joinToString("\n"))
            .putInt("noteLimit", session.noteLimit ?: -1)
            .putInt("textLimit", session.textLimit ?: -1)
            .putString("lastServerUrl", session.serverUrl)
            .apply()
        _session.value = session
    }

    fun clear() {
        val last = lastServerUrl
        prefs.edit().clear().putString("lastServerUrl", last).apply()
        _session.value = null
    }

    private fun load(): Session? {
        val token = prefs.getString("token", null) ?: return null
        return Session(
            serverUrl = prefs.getString("serverUrl", null) ?: return null,
            api = prefs.getString("api", null) ?: return null,
            serverName = prefs.getString("serverName", null),
            features = prefs.getStringSet("features", emptySet()) ?: emptySet(),
            username = prefs.getString("username", "") ?: "",
            token = token,
            deviceId = prefs.getString("deviceId", "") ?: "",
            pdslVersion = prefs.getString("pdslVersion", null),
            formats = prefs.getString("formats", null).lines(),
            searchFilters = prefs.getStringSet("searchFilters", emptySet()) ?: emptySet(),
            searchSorts = prefs.getString("searchSorts", null).lines(),
            noteLimit = prefs.getInt("noteLimit", -1).takeIf { it > 0 },
            textLimit = prefs.getInt("textLimit", -1).takeIf { it > 0 },
        )
    }
}

private fun String?.lines(): List<String> = this?.split('\n')?.filter { it.isNotBlank() }.orEmpty()
