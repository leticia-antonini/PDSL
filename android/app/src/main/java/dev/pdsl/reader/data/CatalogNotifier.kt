package dev.pdsl.reader.data

import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** O que o usuário quer ser avisado (SPEC 8.7). Os padrões seguem a tabela da spec. */
data class NotificationPrefs(
    /** Capítulos novos de publicações que o usuário já começou. */
    val newParts: Boolean = true,
    /** Volume novo de uma série em que o usuário leu algum volume. */
    val newVolumes: Boolean = true,
    /** Qualquer outra publicação incluída. */
    val otherAdditions: Boolean = false,
    /** Intervalo da consulta em segundo plano, em minutos (mínimo do Android: 15). */
    val intervalMinutes: Int = 60,
) {
    val anyOn: Boolean get() = newParts || newVolumes || otherAdditions
}

/** Uma notificação a mostrar. [key] agrupa: a mesma chave substitui a notificação anterior. */
data class CatalogAlert(
    val key: String,
    val kind: Kind,
    val publicationId: String,
    val title: String,
    val text: String,
) {
    enum class Kind { NewParts, NewVolume, NewBooks }
}

/**
 * Regras da SPEC 8.7, sem dependência do Android, para poder testar:
 * - capítulos novos (`newParts`) de publicação com progresso;
 * - `publication.added` de uma série em que o usuário leu algum volume;
 * - outras inclusões, juntas numa só notificação;
 * - `updated` só de metadados ou capa, e `removed`, não notificam.
 */
object CatalogAlerts {
    fun build(
        changes: List<CatalogChange>,
        started: Set<String>,
        readSeries: Set<String>,
        prefs: NotificationPrefs,
        serverName: String?,
    ): List<CatalogAlert> {
        val alerts = mutableListOf<CatalogAlert>()

        // Capítulos novos, um aviso por publicação.
        if (prefs.newParts) {
            changes.asSequence()
                .filter { it.type == CatalogChange.UPDATED && it.newParts.isNotEmpty() && it.publication != null }
                .filter { it.publication!!.id in started }
                .groupBy { it.publication!!.id }
                .forEach { (id, list) ->
                    val pub = list.last().publication!!
                    val parts = list.flatMap { it.newParts }.distinctBy { it.fileId }
                    alerts += CatalogAlert("pub:$id", CatalogAlert.Kind.NewParts, id, pub.title, partsText(parts))
                }
        }

        val added = changes.filter { it.type == CatalogChange.ADDED && it.publication != null }
            .distinctBy { it.publication!!.id }
            .filter { it.publication!!.id !in started }
        val (inReadSeries, others) = added.partition { c -> c.publication!!.series?.id?.let { it in readSeries } == true }

        // Volume novo, um aviso por série.
        if (prefs.newVolumes) {
            inReadSeries.groupBy { it.publication!!.series!!.id!! }.forEach { (seriesId, list) ->
                val pubs = list.map { it.publication!! }.sortedBy { it.series?.position ?: Double.MAX_VALUE }
                val series = pubs.first().series!!
                val text = if (pubs.size == 1) {
                    val p = pubs.single()
                    SeriesOrder.positionLabel(p.series?.position)?.let { "Volume $it: ${p.title}" } ?: p.title
                } else {
                    val positions = pubs.mapNotNull { SeriesOrder.positionLabel(it.series?.position) }
                    if (positions.size == pubs.size) "Volumes ${joinPt(positions)}" else "${pubs.size} volumes novos"
                }
                alerts += CatalogAlert("series:$seriesId", CatalogAlert.Kind.NewVolume, pubs.first().id, "Novo volume de ${series.name}", text)
            }
        }

        // Demais inclusões, numa só notificação.
        val rest = if (prefs.newVolumes) others else others + inReadSeries
        if (prefs.otherAdditions && rest.isNotEmpty()) {
            val where = serverName?.let { " em $it" } ?: ""
            val first = rest.first().publication!!
            val (title, text) = if (rest.size == 1) {
                "Novo livro$where" to first.title
            } else {
                "${rest.size} novos livros$where" to rest.take(3).joinToString(", ") { it.publication!!.title } +
                    if (rest.size > 3) "…" else ""
            }
            alerts += CatalogAlert("new-books", CatalogAlert.Kind.NewBooks, first.id, title, text)
        }
        return alerts
    }

    /** "capítulo 4 disponível", "capítulos 4 a 7 disponíveis", "capítulos 4, 6 e 9 disponíveis". */
    fun partsText(parts: List<NewPart>): String {
        val numbers = parts.mapNotNull { it.part?.number ?: it.part?.index?.toDouble() }.distinct().sorted()
        if (numbers.isEmpty() || numbers.size != parts.size) {
            return if (parts.size == 1) "1 capítulo novo disponível" else "${parts.size} capítulos novos disponíveis"
        }
        val labels = numbers.map { SeriesOrder.positionLabel(it)!! }
        if (numbers.size == 1) {
            val title = parts.single().part?.title?.let { ": $it" } ?: ""
            return "Capítulo ${labels.single()}$title disponível"
        }
        val contiguous = numbers.all { it % 1.0 == 0.0 } && numbers.last() - numbers.first() == (numbers.size - 1).toDouble()
        return if (contiguous) "Capítulos ${labels.first()} a ${labels.last()} disponíveis"
        else "Capítulos ${joinPt(labels)} disponíveis"
    }

    private fun joinPt(items: List<String>): String =
        if (items.size <= 1) items.joinToString() else items.dropLast(1).joinToString(", ") + " e " + items.last()
}

/**
 * Descobre novidades do catálogo (SPEC 8.7): pelo WebSocket com o app aberto e por
 * `GET /catalog/changes` na tarefa periódica. Não notifica duas vezes a mesma mudança.
 */
class CatalogNotifier(
    private val api: PdslApi,
    private val store: LocalStore,
    private val session: () -> Session?,
    private val prefs: () -> NotificationPrefs,
    private val post: (List<CatalogAlert>) -> Unit,
) {
    private val lock = Mutex()

    val enabled: Boolean get() = session()?.hasCatalogEvents == true

    /** Consulta periódica. Na primeira vez (ou depois de um `410`) só marca o ponto de partida. */
    suspend fun poll() = lock.withLock {
        if (!enabled) return@withLock
        val since = store.value.catalogSince
        val page = try {
            api.catalogChanges(since)
        } catch (e: ApiException) {
            if (!e.isSinceTooOld) throw e
            store.update { it.copy(catalogSince = null) }
            api.catalogChanges(null)
        }
        if (since != null && page.changes.isNotEmpty()) handle(page.changes)
        page.until?.let { until -> store.update { it.copy(catalogSince = until) } }
    }

    /** Mudança recebida pelo WebSocket. Só notifica se o ponto de partida já existe. */
    suspend fun onLive(change: CatalogChange) = lock.withLock {
        if (store.value.catalogSince == null) return@withLock
        handle(listOf(change))
    }

    private suspend fun handle(changes: List<CatalogChange>) {
        val seen = store.value.seenChanges.toSet()
        val fresh = changes.filter { it.id !in seen }.distinctBy { it.id }
        if (fresh.isEmpty()) return
        store.update { it.copy(seenChanges = (it.seenChanges + fresh.map { c -> c.id }).takeLast(MAX_SEEN)) }

        val p = prefs()
        if (!p.anyOn) return
        val started = store.value.progress.keys
        val readSeries = if (fresh.any { it.type == CatalogChange.ADDED && it.publication?.series?.id != null }) {
            readingSeries(started)
        } else emptySet()
        val alerts = CatalogAlerts.build(fresh, started, readSeries, p, session()?.serverName)
        if (alerts.isNotEmpty()) post(alerts)
    }

    /**
     * Séries das publicações com progresso. A série vem de `/catalog/reading`, guardada por
     * publicação; só busca de novo quando aparece uma publicação com progresso ainda não vista.
     */
    private suspend fun readingSeries(started: Set<String>): Set<String> {
        val known = store.value.seriesOf
        if (started.any { it !in known }) {
            try {
                val found = mutableMapOf<String, String>()
                var next: String? = "/catalog/reading"
                var pages = 0
                while (next != null && pages++ < 20) {
                    val feed = api.feed(next)
                    feed.publications.forEach { found[it.id] = it.series?.id ?: "" }
                    next = feed.page?.next
                }
                // Publicações sem série ficam com "" para não buscar de novo.
                val update = started.associateWith { found[it] ?: known[it] ?: "" }
                store.update { it.copy(seriesOf = update) }
            } catch (e: Exception) {
                Log.d(TAG, "Não foi possível ler /catalog/reading: ${e.message}")
            }
        }
        val map = store.value.seriesOf
        return started.mapNotNull { map[it]?.takeIf { s -> s.isNotEmpty() } }.toSet()
    }

    companion object {
        private const val TAG = "PdslCatalog"
        const val MAX_SEEN = 500
    }
}
