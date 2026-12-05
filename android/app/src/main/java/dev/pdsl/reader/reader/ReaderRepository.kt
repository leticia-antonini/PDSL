@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.pdsl.reader.reader

import android.app.Application
import dev.pdsl.reader.AppContainer
import dev.pdsl.reader.data.Locator
import dev.pdsl.reader.data.MediaTypes
import dev.pdsl.reader.data.PubFile
import dev.pdsl.reader.data.Publication
import dev.pdsl.reader.data.TextContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.publication.services.positions
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import java.io.IOException
import org.readium.r2.shared.publication.Locator as RLocator
import org.readium.r2.shared.publication.Publication as RPublication

/** O que abrir quando o usuário toca em "Ler". */
sealed interface OpenDecision {
    data object Epub : OpenDecision
    data class Paged(val fileId: String) : OpenDecision
}

/** Livro EPUB aberto pelo Readium, entregue à [dev.pdsl.reader.reader.epub.EpubReaderActivity]. */
class EpubSession(
    val publication: Publication,
    val file: PubFile,
    val readium: RPublication,
    val initialLocator: RLocator?,
)

/**
 * Decide qual arquivo abrir (SPEC 6.7) e prepara o EPUB com o Readium. O PDF e os
 * quadrinhos são abertos pelo leitor paginado próprio do app.
 */
class ReaderRepository(private val app: Application, private val container: AppContainer) {
    private val httpClient = DefaultHttpClient()
    private val assetRetriever = AssetRetriever(app.contentResolver, httpClient)
    private val opener = PublicationOpener(
        publicationParser = DefaultPublicationParser(app, httpClient, assetRetriever, pdfFactory = null),
    )

    @Volatile
    var epub: EpubSession? = null
        private set

    suspend fun prepare(publicationId: String, requestedFileId: String?): OpenDecision {
        val publication = container.store.value.publications[publicationId]
            ?: container.api.publication(publicationId)
        val saved = container.sync.resolveOnOpen(publicationId)
        val plan = ReadingPlan.plan(publication, requestedFileId, saved, container.downloads::isDownloaded)
            ?: throw IOException("Baixe um arquivo desta publicação para ler.")
        if (plan.file.mediaType != MediaTypes.EPUB) return OpenDecision.Paged(plan.file.id)

        val local = container.downloads.localFile(plan.file.id) ?: throw IOException("O arquivo não está baixado.")
        val readium = openReadium(local)
        val initial = when (val start = plan.start) {
            StartPosition.Beginning -> null
            is StartPosition.Exact -> toReadium(readium, start.locator) ?: approximate(readium, start.locator.progression)
            is StartPosition.Approximate -> approximate(readium, start.progression)
        }
        clear()
        epub = EpubSession(publication, plan.file, readium, initial)
        return OpenDecision.Epub
    }

    fun clear() {
        epub?.readium?.close()
        epub = null
    }

    /**
     * Próximo volume da série (SPEC 4.9), para oferecer ao terminar uma publicação.
     * `null` se a publicação não tem série, se o servidor não oferece séries ou se é o último.
     */
    suspend fun nextVolume(publication: Publication): Publication? {
        val series = publication.series ?: return null
        val seriesId = series.id ?: return null
        if (container.sessions.current?.hasSeries != true || series.position == null) return null
        return runCatching {
            val all = mutableListOf<Publication>()
            var next: String? = "/series/${java.net.URLEncoder.encode(seriesId, "UTF-8")}/publications"
            var pages = 0
            while (next != null && pages++ < 10) {
                val feed = container.api.feed(next)
                all += feed.publications
                next = feed.page?.next
            }
            dev.pdsl.reader.data.SeriesOrder.nextVolume(publication, all.distinctBy { it.id })
        }.getOrNull()
    }

    private suspend fun openReadium(file: java.io.File): RPublication = withContext(Dispatchers.IO) {
        val asset = assetRetriever.retrieve(file).getOrNull()
            ?: throw IOException("Não foi possível ler o EPUB.")
        opener.open(asset, allowUserInteraction = false).getOrNull()
            ?: throw IOException("EPUB inválido ou protegido.")
    }

    companion object {
        /** Localizador `epub` do PDSL (SPEC 6.2) → Readium. `null` se o capítulo não existir mais. */
        fun toReadium(readium: RPublication, locator: Locator): RLocator? {
            if (locator.type != Locator.TYPE_EPUB) return null
            val href = locator.href?.substringBefore('#') ?: return null
            val link: Link = readium.readingOrder.firstOrNull { hrefPath(it.url()) == href }
                ?: return null
            val base = readium.locatorFromLink(link) ?: return null
            return base
                .copyWithLocations(
                    progression = locator.chapterProgression ?: 0.0,
                    totalProgression = locator.progression,
                )
                .copy(
                    text = RLocator.Text(
                        before = locator.text?.before,
                        highlight = locator.text?.highlight,
                        after = locator.text?.after,
                    ),
                )
        }

        /** Só a fração global: usa a lista de posições do Readium (SPEC 6.7, outro formato). */
        suspend fun approximate(readium: RPublication, progression: Double): RLocator? {
            val positions = readium.positions()
            if (positions.isEmpty()) return null
            return positions.lastOrNull { (it.locations.totalProgression ?: 0.0) <= progression } ?: positions.first()
        }

        /** Readium → localizador `epub` do PDSL. O `href` é o caminho a partir da raiz do ZIP. */
        fun fromReadium(locator: RLocator): Locator = Locator(
            type = Locator.TYPE_EPUB,
            progression = round4(locator.locations.totalProgression ?: 0.0),
            href = hrefPath(locator.href),
            chapterProgression = round4(locator.locations.progression ?: 0.0),
            text = locator.text.takeIf { it.highlight != null || it.before != null || it.after != null }?.let {
                TextContext(it.before?.takeLast(64), it.highlight?.take(128), it.after?.take(64))
            },
        )

        /**
         * Seleção do Readium → localizadores `locator` e `end` de um destaque (SPEC 7.2). O texto
         * selecionado vai inteiro (até [textLimit]) e o contexto com até 64 caracteres de cada lado.
         * Sem CFI: o Readium reencontra o trecho pelo texto (SPEC 7.7).
         */
        fun highlightFromSelection(locator: RLocator, textLimit: Int): Pair<Locator, Locator> {
            val base = fromReadium(locator)
            val start = base.copy(
                text = TextContext(
                    before = locator.text.before?.takeLast(64),
                    highlight = locator.text.highlight?.take(textLimit),
                    after = locator.text.after?.take(64),
                ),
            )
            val end = base.copy(text = null)
            return start to end
        }

        /** Caminho decodificado e sem fragmento, como o servidor informa (ex.: "OEBPS/cap07.xhtml"). */
        private fun hrefPath(url: org.readium.r2.shared.util.Url): String =
            (url.path ?: url.toString()).substringBefore('#').removePrefix("/")

        private fun round4(v: Double) = Math.round(v * 10_000) / 10_000.0
    }
}
