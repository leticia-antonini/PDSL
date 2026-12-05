package dev.pdsl.reader.data

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

/**
 * Marcadores, destaques e notas (SPEC 7), com sincronização offline:
 *
 * - Toda criação, edição ou exclusão é gravada localmente como pendente e enviada na hora.
 * - Sem rede, fica pendente e vai no próximo `syncAll` (ao abrir o app ou reconectar).
 * - Conflitos: "o mais recente vence" pelo `updatedAt`; no `409`, a versão do servidor substitui a local.
 */
class AnnotationManager(
    private val api: PdslApi,
    private val store: LocalStore,
    private val session: () -> Session?,
    private val events: SharedFlow<ServerEvent>,
    private val scope: CoroutineScope,
    private val clock: () -> Instant,
) {
    private val pushLock = Mutex()
    private val pullLock = Mutex()

    val enabled: Boolean get() = session()?.hasAnnotations == true

    init {
        scope.launch {
            events.collect { event ->
                when (event) {
                    is ServerEvent.AnnotationUpdated -> merge(event.annotation)
                    // Eventos perdidos durante a desconexão não são reenviados (SPEC 8.5).
                    is ServerEvent.Ready -> syncAll()
                    else -> Unit
                }
            }
        }
    }

    /** Anotações visíveis de uma publicação, em ordem de leitura. */
    fun flow(publicationId: String): Flow<List<Annotation>> =
        store.state.map { visible(it, publicationId) }.distinctUntilChanged()

    fun current(publicationId: String): List<Annotation> = visible(store.value, publicationId)

    // ------------------------------------------------------------ Escrita

    fun create(
        publicationId: String,
        file: PubFile,
        kind: String,
        locator: Locator,
        end: Locator? = null,
        rects: List<Rect>? = null,
        color: String? = null,
        note: String? = null,
    ): Annotation {
        val now = Rfc3339.format(clock())
        val annotation = Annotation(
            id = uuidV7(clock().toEpochMilli()),
            publicationId = publicationId,
            kind = kind,
            createdAt = now,
            updatedAt = now,
            fileId = file.id,
            fileSha256 = file.sha256,
            locator = locator,
            end = end,
            rects = rects,
            color = color.takeIf { kind == Annotation.HIGHLIGHT },
            note = note?.trim()?.takeIf { it.isNotEmpty() },
        )
        saveLocal(annotation)
        return annotation
    }

    /**
     * Edita cor e nota (SPEC 7.2: destaque com nota opcional; marcador com rótulo opcional;
     * nota de ponto com texto obrigatório). Nota de ponto sem texto é apagada.
     */
    fun edit(id: String, color: String?, note: String?) {
        val old = store.value.annotations[id]?.annotation ?: return
        val text = note?.trim()?.takeIf { it.isNotEmpty() }
        if (old.kind == Annotation.NOTE && text == null) return delete(id)
        saveLocal(
            old.copy(
                color = color.takeIf { old.kind == Annotation.HIGHLIGHT },
                note = text,
                updatedAt = Rfc3339.format(clock()),
            ),
        )
    }

    fun delete(id: String) {
        val old = store.value.annotations[id]?.annotation ?: return
        saveLocal(Annotation.tombstone(old, Rfc3339.format(clock())))
    }

    private fun saveLocal(annotation: Annotation) {
        store.update { it.copy(annotations = it.annotations + (annotation.id to LocalAnnotation(annotation, dirty = true))) }
        scope.launch { push(annotation.id) }
    }

    private suspend fun push(id: String) = pushLock.withLock {
        if (!enabled) return@withLock
        val entry = store.value.annotations[id] ?: return@withLock
        if (!entry.dirty) return@withLock
        val sent = entry.annotation
        try {
            when (val result = api.putAnnotation(sent)) {
                is AnnotationPutResult.Saved -> store.update { s ->
                    val now = s.annotations[id]
                    // Só limpa a pendência se nada mudou durante o envio.
                    if (now?.annotation?.updatedAt != sent.updatedAt) return@update s
                    s.copy(annotations = s.withServer(result.annotation))
                }
                is AnnotationPutResult.Stale -> store.update { s ->
                    val now = s.annotations[id]
                    if (now != null && now.annotation.updatedAt != sent.updatedAt && AnnotationRules.isNewer(now.annotation, result.current)) {
                        s // o usuário editou de novo depois: essa edição ainda vence.
                    } else {
                        s.copy(annotations = s.withServer(result.current))
                    }
                }
            }
        } catch (e: ApiException) {
            Log.w(TAG, "PUT /annotations falhou: ${e.status} ${e.message}")
            if (e.status in 400..499 && e.status != 401 && e.status != 429) {
                // Erro definitivo (ex.: publicação removida antes do primeiro envio): não adianta repetir.
                store.update { s ->
                    val now = s.annotations[id] ?: return@update s
                    if (now.annotation.deleted) s.copy(annotations = s.annotations - id)
                    else s.copy(annotations = s.annotations + (id to now.copy(dirty = false)))
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Sem conexão, anotação fica pendente: ${e.message}")
        }
    }

    // ------------------------------------------------------------ Leitura

    /** Envia pendências e busca o que mudou em outros aparelhos (SPEC 7.6). */
    suspend fun syncAll() = pullLock.withLock {
        if (!enabled) return@withLock
        store.value.annotations.filterValues { it.dirty }.keys.forEach { push(it) }
        try {
            val since = store.value.annotationsSince
            var full = since == null
            val page = try {
                api.annotationsSince(since)
            } catch (e: ApiException) {
                if (!e.isSinceTooOld || since == null) throw e
                full = true
                api.annotationsSince(null)
            }
            store.update { s ->
                var map = s.annotations
                page.annotations.forEach { map = AnnotationRules.merge(map, it) }
                if (full) {
                    // Sem `since` não vêm lápides: o que não veio e não está pendente foi apagado.
                    val ids = page.annotations.map { it.id }.toSet()
                    map = map.filter { (id, local) -> local.dirty || id in ids }
                }
                s.copy(annotations = map, annotationsSince = page.until ?: s.annotationsSince)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Sincronização de anotações falhou: ${e.message}")
        }
    }

    private fun merge(remote: Annotation) {
        store.update { s -> s.copy(annotations = AnnotationRules.merge(s.annotations, remote)) }
    }

    private fun LocalState.withServer(a: Annotation): Map<String, LocalAnnotation> =
        if (a.deleted) annotations - a.id else annotations + (a.id to LocalAnnotation(a, dirty = false))

    private fun visible(state: LocalState, publicationId: String): List<Annotation> =
        state.annotations.values.asSequence()
            .map { it.annotation }
            .filter { it.publicationId == publicationId && !it.deleted }
            .sortedWith(compareBy({ it.locator?.progression ?: 0.0 }, { it.createdAt }, { it.id }))
            .toList()

    companion object {
        private const val TAG = "PdslAnnotations"
        private val random = SecureRandom()

        /** UUID versão 7 (RFC 9562), recomendado pela SPEC 7.1: ordenável pelo horário de criação. */
        fun uuidV7(epochMillis: Long): String {
            val bytes = ByteArray(16).also { random.nextBytes(it) }
            for (i in 0 until 6) bytes[i] = (epochMillis ushr (40 - 8 * i)).toByte()
            bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x70).toByte()
            bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
            var msb = 0L
            var lsb = 0L
            for (i in 0 until 8) msb = (msb shl 8) or (bytes[i].toLong() and 0xff)
            for (i in 8 until 16) lsb = (lsb shl 8) or (bytes[i].toLong() and 0xff)
            return UUID(msb, lsb).toString()
        }
    }
}

/** Regras puras de conflito, separadas para os testes. */
object AnnotationRules {
    /** `true` se [a] for estritamente mais recente que [b] pelo `updatedAt` (SPEC 7.1). */
    fun isNewer(a: Annotation, b: Annotation): Boolean {
        val ta = Rfc3339.parse(a.updatedAt) ?: return false
        val tb = Rfc3339.parse(b.updatedAt) ?: return true
        return ta.isAfter(tb)
    }

    /**
     * Junta uma versão recebida do servidor (lista ou WebSocket) à cópia local: fica a de
     * `updatedAt` mais novo. Em empate, vale a do servidor. Lápides apagam a cópia local.
     */
    fun merge(local: Map<String, LocalAnnotation>, remote: Annotation): Map<String, LocalAnnotation> {
        val mine = local[remote.id]
        if (mine != null && isNewer(mine.annotation, remote)) return local
        return if (remote.deleted) local - remote.id else local + (remote.id to LocalAnnotation(remote, dirty = false))
    }
}

/** Lápide (SPEC 7.3): só os campos necessários, com `deleted: true`. */
fun Annotation.Companion.tombstone(old: Annotation, updatedAt: String) = Annotation(
    id = old.id,
    publicationId = old.publicationId,
    kind = old.kind,
    createdAt = old.createdAt,
    updatedAt = updatedAt,
    deleted = true,
)
