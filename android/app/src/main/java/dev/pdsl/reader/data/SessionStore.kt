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
) {
    val hasEvents get() = "events" in features
    val hasSearch get() = "search" in features
    val hasProgress get() = "progress" in features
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
        )
    }
}
