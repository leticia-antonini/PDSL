package dev.pdsl.reader.data

import java.net.URLEncoder

/**
 * Busca com filtros (SPEC 4.3). Filtros repetidos valem como OU; filtros diferentes, como E.
 * O app só usa os filtros e ordenações que o servidor anuncia em `search` na descoberta.
 */
data class SearchQuery(
    val q: String = "",
    val authors: List<String> = emptyList(),
    val series: List<String> = emptyList(),
    val seriesIds: List<String> = emptyList(),
    val languages: List<String> = emptyList(),
    val formats: List<String> = emptyList(),
    val identifiers: List<String> = emptyList(),
    val sort: String? = null,
) {
    val isEmpty: Boolean
        get() = q.isBlank() && authors.isEmpty() && series.isEmpty() && seriesIds.isEmpty() &&
            languages.isEmpty() && formats.isEmpty() && identifiers.isEmpty()

    /** Quantos filtros (fora o texto) estão ativos, para o selo do botão "Filtros". */
    val filterCount: Int
        get() = authors.size + series.size + seriesIds.size + languages.size + formats.size + identifiers.size

    /** `href` da primeira página. As seguintes vêm sempre de `page.next` (SPEC 4.2). */
    fun toHref(): String {
        val params = buildList {
            q.trim().takeIf { it.isNotEmpty() }?.let { add("q" to it) }
            authors.forEach { add("author" to it) }
            series.forEach { add("series" to it) }
            seriesIds.forEach { add("seriesId" to it) }
            languages.forEach { add("language" to it) }
            formats.forEach { add("format" to it) }
            identifiers.forEach { add("identifier" to it) }
            sort?.let { add("sort" to it) }
        }.filter { it.second.isNotBlank() }
        if (params.isEmpty()) return "/catalog/search"
        return "/catalog/search?" + params.joinToString("&") { (k, v) -> "$k=${encode(v)}" }
    }

    /** Remove o que o servidor não anunciou (SPEC 4.3: o cliente não deveria usar outros filtros). */
    fun restrictTo(filters: Collection<String>, sorts: Collection<String>): SearchQuery {
        if (filters.isEmpty() && sorts.isEmpty()) return this
        return copy(
            authors = authors.takeIf { "author" in filters }.orEmpty(),
            series = series.takeIf { "series" in filters }.orEmpty(),
            seriesIds = seriesIds.takeIf { "seriesId" in filters }.orEmpty(),
            languages = languages.takeIf { "language" in filters }.orEmpty(),
            formats = formats.takeIf { "format" in filters }.orEmpty(),
            identifiers = identifiers.takeIf { "identifier" in filters }.orEmpty(),
            sort = sort?.takeIf { it in sorts },
        )
    }

    companion object {
        fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        val SORT_LABELS = linkedMapOf(
            "relevance" to "Relevância",
            "title" to "Título",
            "added" to "Mais recentes no servidor",
            "published" to "Data de publicação",
            "series" to "Série e volume",
        )
    }
}

/** Esquemas de identificadores externos registrados (SPEC 4.10). */
object ExternalIds {
    data class Scheme(val label: String, val url: String?)

    val schemes: Map<String, Scheme> = mapOf(
        "isbn" to Scheme("ISBN", null),
        "issn" to Scheme("ISSN", null),
        "asin" to Scheme("Amazon", "https://www.amazon.com/dp/{v}"),
        "doi" to Scheme("DOI", "https://doi.org/{v}"),
        "openlibrary" to Scheme("Open Library", "https://openlibrary.org/books/{v}"),
        "google-books" to Scheme("Google Livros", "https://books.google.com/books?id={v}"),
        "goodreads" to Scheme("Goodreads", "https://www.goodreads.com/book/show/{v}"),
        "anilist" to Scheme("AniList", "https://anilist.co/manga/{v}"),
        "myanimelist" to Scheme("MyAnimeList", "https://myanimelist.net/manga/{v}"),
        "mangadex" to Scheme("MangaDex", "https://mangadex.org/title/{v}"),
        "mangaupdates" to Scheme("MangaUpdates", null),
        "kitsu" to Scheme("Kitsu", "https://kitsu.app/manga/{v}"),
        "comicvine" to Scheme("Comic Vine", "https://comicvine.gamespot.com/x/{v}/"),
    )

    /** Esquemas desconhecidos (inclusive os privados `x-…`) são ignorados (SPEC 4.10). */
    fun known(ids: List<Identifier>): List<Identifier> = ids.filter { it.scheme.lowercase() in schemes }

    fun label(id: Identifier): String = schemes[id.scheme.lowercase()]?.label ?: id.scheme

    fun url(id: Identifier): String? {
        val template = schemes[id.scheme.lowercase()]?.url ?: return null
        val scheme = id.scheme.lowercase()
        // Open Library: só edições (`…M`) têm página em /books.
        if (scheme == "openlibrary" && !id.value.endsWith("M")) {
            return "https://openlibrary.org/works/${SearchQuery.encode(id.value)}"
        }
        return template.replace("{v}", SearchQuery.encode(id.value))
    }
}

object SeriesOrder {
    private val seriesPath = Regex("""(?:^|/)series/([^/?#]+)/publications(?:[?#].*)?$""")

    /** Reconhece o `href` de `/series/{id}/publications` em links de navegação (ex.: "Séries"). */
    fun seriesIdFromHref(href: String): String? =
        seriesPath.find(href)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }

    /**
     * Próximo volume depois de [current] numa lista de publicações da série: a menor
     * `series.position` maior que a atual. Sem posição, não há como saber.
     */
    fun nextVolume(current: Publication, inSeries: List<Publication>): Publication? {
        val position = current.series?.position ?: return null
        return inSeries
            .filter { it.id != current.id }
            .mapNotNull { p -> p.series?.position?.let { it to p } }
            .filter { it.first > position }
            .minByOrNull { it.first }
            ?.second
    }

    fun positionLabel(position: Double?): String? = position?.let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }

    fun statusLabel(status: String?): String? = when (status) {
        "ongoing" -> "Em andamento"
        "completed" -> "Completa"
        "hiatus" -> "Em hiato"
        "cancelled" -> "Cancelada"
        else -> null
    }
}
