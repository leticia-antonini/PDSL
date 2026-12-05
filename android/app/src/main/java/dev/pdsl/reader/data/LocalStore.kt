package dev.pdsl.reader.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class LocalProgress(
    val progress: Progress,
    /** `true` enquanto a posição ainda não foi aceita pelo servidor (SPEC 6.6). */
    val dirty: Boolean,
)

@Serializable
data class DownloadedFile(
    val fileId: String,
    val publicationId: String,
    val mediaType: String,
    val path: String,
    val sha256: String? = null,
    val pages: Int? = null,
)

@Serializable
data class LocalState(
    val progress: Map<String, LocalProgress> = emptyMap(),
    val downloads: Map<String, DownloadedFile> = emptyMap(),
    /** Publicações com algum arquivo baixado, para a biblioteca funcionar offline. */
    val publications: Map<String, Publication> = emptyMap(),
    /** Data (relógio do servidor) da última sincronização em lote bem-sucedida. */
    val lastSync: String? = null,
)

/**
 * Estado local do app, persistido num único arquivo JSON. O volume de dados é pequeno
 * (uma posição por publicação), então um arquivo reescrito por inteiro é suficiente.
 */
class LocalStore(private val file: File, private val json: Json) {
    private val _state = MutableStateFlow(load())
    val state: StateFlow<LocalState> = _state.asStateFlow()

    val value: LocalState get() = _state.value

    fun update(transform: (LocalState) -> LocalState) {
        synchronized(this) {
            _state.update(transform)
            write(_state.value)
        }
    }

    fun clear() = update { LocalState() }

    private fun load(): LocalState = runCatching {
        if (file.exists()) json.decodeFromString(LocalState.serializer(), file.readText()) else LocalState()
    }.getOrElse { LocalState() }

    private fun write(state: LocalState) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(LocalState.serializer(), state))
        tmp.renameTo(file)
    }
}
