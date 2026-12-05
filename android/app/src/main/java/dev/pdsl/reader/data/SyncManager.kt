package dev.pdsl.reader.data

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant

/** Mudança de posição que veio de outro dispositivo (via WebSocket, `409` ou sincronização em lote). */
sealed interface RemoteChange {
    val publicationId: String
    data class Updated(val progress: Progress) : RemoteChange {
        override val publicationId get() = progress.publicationId
    }
    data class Deleted(override val publicationId: String) : RemoteChange
}

/**
 * Sincronização da posição de leitura (SPEC 6).
 *
 * - Toda posição é gravada primeiro localmente, com `readAt`, e marcada como pendente.
 * - O envio (`PUT`) acontece no máximo a cada 30 s durante a leitura, e na hora ao fechar o
 *   livro ou ir para segundo plano.
 * - Conflitos seguem "o mais recente vence" pelo `readAt`.
 */
class SyncManager(
    private val api: PdslApi,
    private val store: LocalStore,
    private val sessions: SessionStore,
    private val events: EventsClient,
    private val scope: CoroutineScope,
) {
    private val _remote = MutableSharedFlow<RemoteChange>(extraBufferCapacity = 64)
    val remoteChanges: SharedFlow<RemoteChange> = _remote

    private val pushLock = Mutex()
    private val pullLock = Mutex()
    private val scheduled = mutableMapOf<String, Job>()
    private val lastPushAt = mutableMapOf<String, Long>()

    /** Diferença estimada entre o relógio do servidor e o do aparelho, a partir de `ready.serverTime`. */
    @Volatile private var clockOffsetMs = 0L

    init {
        scope.launch {
            events.events.collect { event ->
                when (event) {
                    is ServerEvent.Ready -> onReady(event)
                    is ServerEvent.ProgressUpdated -> mergeRemote(event.progress)
                    is ServerEvent.ProgressDeleted -> applyDeletion(event.publicationId, Rfc3339.parse(event.deletedAt))
                    else -> Unit
                }
            }
        }
    }

    fun now(): Instant = Instant.now().plusMillis(clockOffsetMs)

    fun local(publicationId: String): Progress? = store.value.progress[publicationId]?.progress

    // ------------------------------------------------------------ Escrita

    /** Registra a posição atual do leitor. Barato: pode ser chamado a cada virada de página. */
    fun record(publicationId: String, fileId: String, fileSha256: String?, locator: Locator): Progress {
        val previous = local(publicationId)
        if (previous != null && previous.fileId == fileId && previous.locator == locator) return previous
        val progress = Progress(
            publicationId = publicationId,
            fileId = fileId,
            fileSha256 = fileSha256,
            locator = locator,
            readAt = Rfc3339.format(now()),
            deviceId = sessions.current?.deviceId,
        )
        store.update { it.copy(progress = it.progress + (publicationId to LocalProgress(progress, dirty = true))) }
        schedulePush(publicationId)
        return progress
    }

    /** Envia já a posição pendente (ao fechar o livro ou ir para segundo plano). */
    fun flush(publicationId: String) {
        synchronized(scheduled) { scheduled.remove(publicationId)?.cancel() }
        scope.launch { push(publicationId) }
    }

    private fun schedulePush(publicationId: String) = synchronized(scheduled) {
        if (scheduled[publicationId]?.isActive == true) return@synchronized
        val elapsed = System.currentTimeMillis() - (lastPushAt[publicationId] ?: 0L)
        val wait = (PUSH_INTERVAL_MS - elapsed).coerceAtLeast(2_000L)
        scheduled[publicationId] = scope.launch {
            delay(wait)
            synchronized(scheduled) { scheduled.remove(publicationId) }
            push(publicationId)
        }
    }

    private suspend fun push(publicationId: String) = pushLock.withLock {
        val entry = store.value.progress[publicationId] ?: return@withLock
        if (!entry.dirty || sessions.current?.hasProgress == false) return@withLock
        val sent = entry.progress
        lastPushAt[publicationId] = System.currentTimeMillis()
        try {
            val update = ProgressUpdate(sent.fileId, sent.fileSha256, sent.locator, sent.readAt)
            when (val result = api.putProgress(publicationId, update)) {
                is PutResult.Saved -> store.update { s ->
                    val current = s.progress[publicationId]
                    // Só limpa a pendência se o usuário não leu mais nada enquanto o envio acontecia.
                    if (current?.progress?.readAt == sent.readAt) {
                        s.copy(progress = s.progress + (publicationId to LocalProgress(result.progress, dirty = false)))
                    } else s
                }
                is PutResult.Conflict -> {
                    // Outro dispositivo tem posição mais recente: ela vence.
                    store.update { s ->
                        val current = s.progress[publicationId]?.progress
                        if (current == null || current.readAt == sent.readAt || isNewer(result.current, current)) {
                            s.copy(progress = s.progress + (publicationId to LocalProgress(result.current, dirty = false)))
                        } else s
                    }
                    _remote.emit(RemoteChange.Updated(result.current))
                }
            }
        } catch (e: ApiException) {
            Log.w(TAG, "PUT /progress falhou: ${e.status} ${e.message}")
            if (e.status in 400..499 && e.status != 401 && e.status != 429) {
                // Erro definitivo (ex.: publicação removida): não adianta repetir.
                store.update { s ->
                    s.copy(progress = s.progress + (publicationId to entry.copy(dirty = false)))
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Sem conexão, posição fica pendente: ${e.message}")
        }
    }

    suspend fun pushAllDirty() {
        store.value.progress.filterValues { it.dirty }.keys.forEach { push(it) }
    }

    // ------------------------------------------------------------ Leitura

    /**
     * Ao abrir um livro (SPEC 6.5): consulta o servidor e fica com a posição mais recente.
     * Sem rede, usa a posição local.
     */
    suspend fun resolveOnOpen(publicationId: String): Progress? {
        val remote = withTimeoutOrNull(4_000) {
            runCatching { api.getProgress(publicationId) }.getOrNull()
        }
        if (remote != null) mergeRemote(remote, notify = false)
        return local(publicationId)
    }

    /** Apaga a posição ("ler de novo do zero"). */
    suspend fun reset(publicationId: String) {
        runCatching { api.deleteProgress(publicationId) }
        store.update { it.copy(progress = it.progress - publicationId) }
    }

    /** Sincronização em lote (SPEC 6.6): envia pendências e busca o que mudou em outros aparelhos. */
    suspend fun syncAll(serverTime: Instant? = null) = pullLock.withLock {
        if (sessions.current?.hasProgress == false) return@withLock
        pushAllDirty()
        try {
            val since = store.value.lastSync
            val page = try {
                api.progressSince(since)
            } catch (e: ApiException) {
                // 410: o servidor descartou o histórico; sincronização completa (SPEC 4.2.1).
                if (e.isSinceTooOld && since != null) api.progressSince(null) else throw e
            }
            page.progress.forEach { mergeRemote(it) }
            page.deleted.forEach { applyDeletion(it.publicationId, Rfc3339.parse(it.deletedAt)) }
            // O próximo `since` é o `until` do servidor, nunca o relógio do aparelho. Um servidor
            // 0.1 não manda `until`: aí vale o horário do servidor recebido no `ready`, com margem.
            val mark = page.until ?: Rfc3339.format((serverTime ?: now()).minus(Duration.ofSeconds(5)))
            store.update { it.copy(lastSync = mark) }
        } catch (e: Exception) {
            Log.d(TAG, "Sincronização em lote falhou: ${e.message}")
        }
    }

    private suspend fun onReady(event: ServerEvent.Ready) {
        val serverTime = Rfc3339.parse(event.serverTime)
        if (serverTime != null) clockOffsetMs = Duration.between(Instant.now(), serverTime).toMillis()
        // Eventos perdidos enquanto desconectado não são reenviados (SPEC 6.8).
        syncAll(serverTime)
    }

    private suspend fun mergeRemote(remote: Progress, notify: Boolean = true) {
        var changed = false
        store.update { s ->
            val local = s.progress[remote.publicationId]?.progress
            if (local == null || isNewer(remote, local)) {
                changed = true
                s.copy(progress = s.progress + (remote.publicationId to LocalProgress(remote, dirty = false)))
            } else s
        }
        if (changed && notify) _remote.emit(RemoteChange.Updated(remote))
    }

    private suspend fun applyDeletion(publicationId: String, deletedAt: Instant?) {
        var removed = false
        store.update { s ->
            val local = s.progress[publicationId] ?: return@update s
            val localAt = Rfc3339.parse(local.progress.readAt)
            // Uma leitura local feita depois da exclusão continua valendo.
            if (deletedAt != null && local.dirty && localAt != null && localAt.isAfter(deletedAt)) return@update s
            removed = true
            s.copy(progress = s.progress - publicationId)
        }
        if (removed) _remote.emit(RemoteChange.Deleted(publicationId))
    }

    companion object {
        private const val TAG = "PdslSync"
        const val PUSH_INTERVAL_MS = 30_000L
    }
}
