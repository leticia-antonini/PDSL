package dev.pdsl.server

import kotlinx.serialization.builtins.ListSerializer
import org.slf4j.LoggerFactory
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.ResultSet
import javax.imageio.ImageIO

data class FileRec(
    val id: String,
    val publicationId: String,
    val mediaType: String,
    val path: String,
    val originalName: String,
    val size: Long,
    val pages: Int?,
    val sha256: String,
    val partIndex: Int?,
    val partNumber: Double?,
    val partTitle: String?,
    val chapters: List<Chapter>?,
    val addedAt: Long,
) {
    fun dto() = FileDto(
        id = id,
        mediaType = mediaType,
        size = size,
        pages = pages,
        sha256 = sha256,
        href = "/files/$id",
        part = partIndex?.let { PartDto(it, partNumber, partTitle) },
        chapters = chapters,
    )
}

data class Collection(val id: String, val slug: String, val title: String, val count: Int = 0)

data class Pub(
    val id: String,
    val title: String,
    val subtitle: String?,
    val authors: List<Author>,
    val seriesId: String?,
    val seriesName: String?,
    val seriesPosition: Double?,
    val language: String?,
    val publisher: String?,
    val published: String?,
    val description: String?,
    val subjects: List<String>,
    val identifiers: List<Identifier>,
    val readingDirection: String,
    val layout: String,
    val hasCover: Boolean,
    val customCover: Boolean,
    val addedAt: Long,
    val updatedAt: Long,
    val files: List<FileRec> = emptyList(),
) {
    fun dto(full: Boolean = true) = PublicationDto(
        id = id,
        title = title,
        subtitle = subtitle,
        authors = authors,
        series = if (seriesId != null && seriesName != null) SeriesDto(seriesId, seriesName, seriesPosition) else null,
        language = language,
        publisher = publisher,
        published = published,
        description = if (full) description else null,
        subjects = if (full) subjects else null,
        identifiers = if (full) identifiers else null,
        addedAt = formatTime(addedAt),
        updatedAt = formatTime(updatedAt),
        readingDirection = readingDirection,
        layout = layout,
        cover = if (hasCover) CoverDto("/publications/$id/cover", "/publications/$id/cover?size=thumb") else null,
        files = files.map { it.dto() },
    )
}

data class SeriesRec(
    val id: String,
    val name: String,
    val description: String?,
    val authors: List<Author>,
    val language: String?,
    val status: String?,
    val totalVolumes: Int?,
    val identifiers: List<Identifier>,
    val customCover: Boolean,
    val addedAt: Long,
    val updatedAt: Long,
    val publicationCount: Int,
    val hasCover: Boolean,
) {
    fun dto() = SeriesFullDto(
        id = id,
        name = name,
        description = description,
        authors = authors,
        language = language,
        status = status,
        totalVolumes = totalVolumes,
        publicationCount = publicationCount,
        identifiers = identifiers,
        cover = if (hasCover) CoverDto("/series/$id/cover", "/series/$id/cover?size=thumb") else null,
        addedAt = formatTime(addedAt),
        updatedAt = formatTime(updatedAt),
    )
}

/** Editable metadata of a publication (admin form). */
data class PubMeta(
    val title: String,
    val subtitle: String? = null,
    val authors: List<Author> = emptyList(),
    val seriesId: String? = null,
    val seriesPosition: Double? = null,
    val language: String? = null,
    val publisher: String? = null,
    val published: String? = null,
    val description: String? = null,
    val subjects: List<String> = emptyList(),
    val identifiers: List<Identifier> = emptyList(),
    val readingDirection: String = "ltr",
    val layout: String = "reflowable",
)

data class SeriesMeta(
    val name: String,
    val description: String? = null,
    val authors: List<Author> = emptyList(),
    val language: String? = null,
    val status: String? = null,
    val totalVolumes: Int? = null,
    val identifiers: List<Identifier> = emptyList(),
)

/** How several uploaded files relate to each other. */
enum class FileMode { ALTERNATIVES, PARTS }

data class ImportCandidate(val path: String, val isDir: Boolean, val files: List<String>, val importedAs: String?)

/** Search filters (spec 4.3). Repeated values of one filter are OR; different filters are AND. */
data class SearchQuery(
    val q: String? = null,
    val authors: List<String> = emptyList(),
    val series: List<String> = emptyList(),
    val seriesIds: List<String> = emptyList(),
    val languages: List<String> = emptyList(),
    val formats: List<String> = emptyList(),
    val identifiers: List<String> = emptyList(),
    val sort: String? = null,
)

/** Receives catalog changes (spec 4.11). */
interface CatalogListener {
    fun added(pubId: String) {}
    fun updated(pubId: String, fields: Set<String>, newParts: List<NewPart> = emptyList()) {}
    fun removed(pubId: String) {}
}

class Library(private val db: Db, private val config: Config) {
    private val log = LoggerFactory.getLogger(Library::class.java)
    private val authorsSer = ListSerializer(Author.serializer())
    private val identifiersSer = ListSerializer(Identifier.serializer())
    private val stringsSer = ListSerializer(kotlinx.serialization.serializer<String>())
    private val chaptersSer = ListSerializer(Chapter.serializer())

    var listener: CatalogListener = object : CatalogListener {}

    init {
        config.libraryDir.mkdirs()
        config.coversDir.mkdirs()
        config.tmpDir.mkdirs()
    }

    // ------------------------------------------------------------ reading

    private val pubSelect = "p.*, s.name AS s_name"
    private val pubFrom = "FROM publications p LEFT JOIN series s ON s.id = p.series_id"

    private fun pubOf(rs: ResultSet) = Pub(
        id = rs.getString("id"),
        title = rs.getString("title"),
        subtitle = rs.getString("subtitle"),
        authors = json.decodeFromString(authorsSer, rs.getString("authors_json")),
        seriesId = rs.getString("series_id"),
        seriesName = rs.getString("s_name"),
        seriesPosition = rs.doubleOrNull("series_position"),
        language = rs.getString("language"),
        publisher = rs.getString("publisher"),
        published = rs.getString("published"),
        description = rs.getString("description"),
        subjects = json.decodeFromString(stringsSer, rs.getString("subjects_json")),
        identifiers = json.decodeFromString(identifiersSer, rs.getString("identifiers_json")),
        readingDirection = rs.getString("reading_direction"),
        layout = rs.getString("layout"),
        hasCover = rs.getInt("has_cover") == 1,
        customCover = rs.getInt("custom_cover") == 1,
        addedAt = rs.getLong("added_at"),
        updatedAt = rs.getLong("updated_at"),
    )

    private fun fileOf(rs: ResultSet) = FileRec(
        id = rs.getString("id"),
        publicationId = rs.getString("publication_id"),
        mediaType = rs.getString("media_type"),
        path = rs.getString("path"),
        originalName = rs.getString("original_name"),
        size = rs.getLong("size"),
        pages = rs.intOrNull("pages"),
        sha256 = rs.getString("sha256"),
        partIndex = rs.intOrNull("part_index"),
        partNumber = rs.doubleOrNull("part_number"),
        partTitle = rs.getString("part_title"),
        chapters = rs.getString("chapters_json")?.let { json.decodeFromString(chaptersSer, it) },
        addedAt = rs.getLong("added_at"),
    )

    private fun Connection.withFiles(pubs: List<Pub>): List<Pub> {
        if (pubs.isEmpty()) return pubs
        val marks = pubs.joinToString(",") { "?" }
        val files = query(
            "SELECT * FROM files WHERE publication_id IN ($marks) ORDER BY media_type, part_index, added_at",
            *pubs.map { it.id }.toTypedArray(), map = ::fileOf,
        ).groupBy { it.publicationId }
        return pubs.map { it.copy(files = files[it.id].orEmpty()) }
    }

    private fun Connection.pageOfPubs(from: String, args: List<Any?>, order: Keyset, req: PageRequest): Page<Pub> {
        val page = keysetPage(pubSelect, from, args, order, req, map = ::pubOf)
        return page.copy(items = withFiles(page.items))
    }

    fun get(id: String): Pub? = db.tx { withFiles(query("SELECT $pubSelect $pubFrom WHERE p.id = ?", id, map = ::pubOf)).firstOrNull() }

    fun file(id: String): FileRec? = db.tx { query("SELECT * FROM files WHERE id = ?", id, map = ::fileOf).firstOrNull() }

    fun fileOnDisk(f: FileRec) = File(config.libraryDir, f.path)

    fun count(): Int = db.tx { query("SELECT COUNT(*) FROM publications") { it.getInt(1) }.first() }

    fun recent(req: PageRequest): Page<Pub> = db.tx { pageOfPubs(pubFrom, emptyList(), SORTS.getValue("added"), req) }

    fun reading(userId: String, req: PageRequest): Page<Pub> = db.tx {
        pageOfPubs(
            "$pubFrom JOIN progress g ON g.publication_id = p.id WHERE g.user_id = ?", listOf(userId),
            Keyset(listOf("g.read_at", "p.id"), desc = true), req,
        )
    }

    fun inCollection(collectionId: String, req: PageRequest): Page<Pub> = db.tx {
        pageOfPubs(
            "$pubFrom JOIN publication_collections pc ON pc.publication_id = p.id WHERE pc.collection_id = ?",
            listOf(collectionId), SORTS.getValue("series"), req,
        )
    }

    fun inSeries(seriesId: String, req: PageRequest): Page<Pub> = db.tx {
        pageOfPubs("$pubFrom WHERE p.series_id = ?", listOf(seriesId), SERIES_ORDER, req)
    }

    /** All volumes of a series in reading order (spec 4.9). */
    fun volumes(seriesId: String): List<Pub> = inSeries(seriesId, PageRequest(10_000, null, "")).items

    fun search(sq: SearchQuery, req: PageRequest): Page<Pub> {
        val where = ArrayList<String>()
        val args = ArrayList<Any?>()
        val terms = fold(sq.q).split(Regex("\\s+")).filter { it.isNotEmpty() }
        terms.forEach { where += "p.search_fold LIKE ? ESCAPE '\\'"; args += "%" + likeEscape(it) + "%" }
        fun anyOf(values: List<String>, clause: (String) -> Pair<String, List<Any?>>) {
            val v = values.map { it.trim() }.filter { it.isNotEmpty() }
            if (v.isEmpty()) return
            val parts = v.map(clause)
            where += parts.joinToString(" OR ", "(", ")") { it.first }
            parts.forEach { args.addAll(it.second) }
        }
        anyOf(sq.authors) { "p.authors_fold LIKE ? ESCAPE '\\'" to listOf("%\u0001" + likeEscape(fold(it)) + "\u0001%") }
        anyOf(sq.series) { "s.name_fold = ?" to listOf(fold(it)) }
        anyOf(sq.seriesIds) { "p.series_id = ?" to listOf(it) }
        anyOf(sq.languages) { "(lower(p.language) = ? OR lower(p.language) LIKE ? ESCAPE '\\')" to listOf(it.lowercase(), likeEscape(it.lowercase()) + "-%") }
        anyOf(sq.formats) { "EXISTS (SELECT 1 FROM files f WHERE f.publication_id = p.id AND f.media_type = ?)" to listOf(it) }
        anyOf(sq.identifiers) { raw ->
            val id = Identifiers.parse(raw).getOrNull()
            if (id == null) "0" to emptyList() else {
                val needle = "%" + likeEscape(json.encodeToString(Identifier.serializer(), id)) + "%"
                "(p.identifiers_json LIKE ? ESCAPE '\\' OR s.identifiers_json LIKE ? ESCAPE '\\')" to listOf(needle, needle)
            }
        }
        val sort = sq.sort?.takeIf { it.isNotEmpty() } ?: if (terms.isNotEmpty()) "relevance" else "title"
        val (order, orderArgs) = if (sort == "relevance") {
            if (terms.isEmpty()) SORTS.getValue("title") to emptyList() else {
                val nq = naturalKey(sq.q)
                Keyset(
                    listOf(
                        "-((p.title_sort = ?) * 8 + (p.title_sort LIKE ? ESCAPE '\\') * 4 + (p.title_sort LIKE ? ESCAPE '\\') * 2 + (COALESCE(s.name_sort, '') LIKE ? ESCAPE '\\'))",
                        "p.title_sort", "p.id",
                    ),
                ) to listOf<Any?>(nq, likeEscape(nq) + "%", "%" + likeEscape(nq) + "%", "%" + likeEscape(nq) + "%")
            }
        } else (SORTS[sort] ?: throw IllegalArgumentException(sort)) to emptyList()
        val from = pubFrom + (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND "))
        // Relevance keys bind arguments in the SELECT, before the WHERE arguments.
        return db.tx {
            if (orderArgs.isEmpty()) pageOfPubs(from, args, order, req)
            else {
                val page = keysetPageWithKeyArgs(from, args, order, orderArgs, req)
                page.copy(items = withFiles(page.items))
            }
        }
    }

    private fun Connection.keysetPageWithKeyArgs(from: String, args: List<Any?>, order: Keyset, keyArgs: List<Any?>, req: PageRequest): Page<Pub> {
        // keysetPage binds `args` once for the SELECT ... FROM (keys come first in the SQL, so prepend their args),
        // and once more for COUNT(*), which has no keys.
        val n = order.keys.size
        if (req.after != null && req.after.size != n) throw InvalidCursor()
        val keyCols = order.keys.mapIndexed { i, k -> "$k AS _k$i" }.joinToString(", ")
        val names = (0 until n).joinToString(", ") { "_k$it" }
        val where = if (req.after != null) "WHERE ($names) > (${(0 until n).joinToString(", ") { "?" }})" else ""
        val sql = "SELECT * FROM (SELECT $pubSelect, $keyCols $from) $where ORDER BY ${(0 until n).joinToString(", ") { "_k$it" }} LIMIT ?"
        val rows = ArrayList<Pair<Pub, List<Any>>>()
        prepareStatement(sql).use { st ->
            bind(st, (keyArgs + args + (req.after ?: emptyList()) + (req.size + 1)).toTypedArray())
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    rows += pubOf(rs) to (0 until n).map { i ->
                        when (val v = rs.getObject("_k$i")) {
                            is Int -> v.toLong()
                            null -> ""
                            else -> v
                        }
                    }
                }
            }
        }
        val total = query("SELECT COUNT(*) $from", *args.toTypedArray()) { it.getInt(1) }.first()
        val page = rows.take(req.size)
        return Page(page.map { it.first }, if (rows.size > req.size) page.last().second else null, total)
    }

    fun allForAdmin(q: String?): List<Pub> =
        search(SearchQuery(q = q, sort = if (q.isNullOrBlank()) "added" else null), PageRequest(100_000, null, "")).items

    /** (name, count) of every author, alphabetically. */
    fun authors(): List<Pair<String, Int>> = db.tx {
        query("SELECT authors_json FROM publications") { json.decodeFromString(authorsSer, it.getString(1)) }
    }.flatten().groupBy { fold(it.name) }.map { (_, list) -> list.first().name to list.size }
        .sortedWith(compareBy { naturalKey(it.first) })

    // ------------------------------------------------------------ series (spec 4.9)

    private fun seriesOf(rs: ResultSet) = SeriesRec(
        id = rs.getString("id"),
        name = rs.getString("name"),
        description = rs.getString("description"),
        authors = json.decodeFromString(authorsSer, rs.getString("authors_json")),
        language = rs.getString("language"),
        status = rs.getString("status"),
        totalVolumes = rs.intOrNull("total_volumes"),
        identifiers = json.decodeFromString(identifiersSer, rs.getString("identifiers_json")),
        customCover = rs.getInt("custom_cover") == 1,
        addedAt = rs.getLong("added_at"),
        updatedAt = rs.getLong("updated_at"),
        publicationCount = 0,
        hasCover = rs.getInt("custom_cover") == 1,
    )

    /** Fills publicationCount and hasCover with one grouped query for the whole list. */
    private fun Connection.withCounts(list: List<SeriesRec>): List<SeriesRec> {
        if (list.isEmpty()) return list
        val counts = query(
            "SELECT series_id, COUNT(*) AS n, SUM(has_cover) AS c FROM publications WHERE series_id IN (${list.joinToString(",") { "?" }}) GROUP BY series_id",
            *list.map { it.id }.toTypedArray(),
        ) { Triple(it.getString(1), it.getInt(2), it.getInt(3)) }.associateBy { it.first }
        return list.map { s ->
            val c = counts[s.id]
            s.copy(publicationCount = c?.second ?: 0, hasCover = s.customCover || (c?.third ?: 0) > 0)
        }
    }

    fun series(id: String): SeriesRec? = db.tx { withCounts(query("SELECT * FROM series WHERE id = ?", id, map = ::seriesOf)).firstOrNull() }

    fun allSeries(): List<SeriesRec> = db.tx { withCounts(query("SELECT * FROM series ORDER BY name_sort, id", map = ::seriesOf)) }

    fun listSeries(q: String?, identifiers: List<String>, languages: List<String>, sort: String?, req: PageRequest): Page<SeriesRec> {
        val where = ArrayList<String>()
        val args = ArrayList<Any?>()
        fold(q).takeIf { it.isNotEmpty() }?.let { where += "s.name_fold LIKE ? ESCAPE '\\'"; args += "%" + likeEscape(it) + "%" }
        identifiers.mapNotNull { Identifiers.parse(it.trim()).getOrNull() }.let { ids ->
            if (identifiers.any { it.isNotBlank() }) {
                if (ids.isEmpty()) where += "0" else {
                    where += ids.joinToString(" OR ", "(", ")") { "s.identifiers_json LIKE ? ESCAPE '\\'" }
                    ids.forEach { args += "%" + likeEscape(json.encodeToString(Identifier.serializer(), it)) + "%" }
                }
            }
        }
        languages.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }?.let { langs ->
            where += langs.joinToString(" OR ", "(", ")") { "(lower(s.language) = ? OR lower(s.language) LIKE ? ESCAPE '\\')" }
            langs.forEach { args += it; args += likeEscape(it) + "-%" }
        }
        val order = when (sort?.takeIf { it.isNotEmpty() } ?: "name") {
            "name" -> Keyset(listOf("s.name_sort", "s.id"))
            "updated" -> Keyset(listOf("s.updated_at", "s.id"), desc = true)
            else -> throw IllegalArgumentException(sort)
        }
        val from = "FROM series s" + (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND "))
        return db.tx {
            val page = keysetPage("s.*", from, args, order, req, map = ::seriesOf)
            page.copy(items = withCounts(page.items))
        }
    }

    fun createSeries(m: SeriesMeta): SeriesRec {
        val name = m.name.trim()
        require(name.isNotEmpty()) { "Informe o nome da série." }
        val id = newId("ser")
        val now = nowMs()
        db.tx {
            update(
                "INSERT INTO series (id, name, name_fold, name_sort, added_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                id, name, fold(name), naturalKey(name), now, now,
            )
        }
        updateSeries(id, m)
        return series(id)!!
    }

    /** Series with this name (and language, when both are known), or a new one. */
    fun findOrCreateSeries(name: String, language: String?): String {
        val existing = db.tx {
            query("SELECT id, language FROM series WHERE name_fold = ? ORDER BY added_at", fold(name)) { it.getString(1) to it.getString(2) }
        }
        val match = existing.firstOrNull { (_, lang) -> lang == null || language == null || lang.equals(language, true) }
        return match?.first ?: createSeries(SeriesMeta(name = name, language = language)).id
    }

    fun updateSeries(id: String, m: SeriesMeta) {
        val name = m.name.trim()
        require(name.isNotEmpty()) { "Informe o nome da série." }
        val renamed = db.tx {
            val old = query("SELECT name FROM series WHERE id = ?", id) { it.getString(1) }.firstOrNull()
            update(
                """UPDATE series SET name = ?, name_fold = ?, name_sort = ?, description = ?, authors_json = ?, language = ?, status = ?,
                   total_volumes = ?, identifiers_json = ?, updated_at = ? WHERE id = ?""",
                name, fold(name), naturalKey(name), m.description.nz(), json.encodeToString(authorsSer, m.authors), m.language.nz(),
                m.status?.takeIf { it in SERIES_STATUS }, m.totalVolumes?.takeIf { it > 0 },
                json.encodeToString(identifiersSer, m.identifiers.distinct()), nowMs(), id,
            )
            old != null && old != name
        }
        if (renamed) {
            // The series name is part of the volumes' search text and of their metadata.
            volumes(id).forEach { reindex(it.id); listener.updated(it.id, setOf("metadata")) }
        }
    }

    fun deleteSeries(id: String) {
        val vols = volumes(id)
        db.tx { update("DELETE FROM series WHERE id = ?", id) }
        seriesCoverFile(id, false).delete()
        seriesCoverFile(id, true).delete()
        vols.forEach { reindex(it.id); listener.updated(it.id, setOf("metadata")) }
    }

    /** Sets the series and position of a publication (admin). */
    fun setSeries(pubId: String, seriesId: String?, position: Double?) {
        val before = get(pubId) ?: return
        if (before.seriesId == seriesId && before.seriesPosition == position) return
        db.tx {
            update("UPDATE publications SET series_id = ?, series_position = ?, updated_at = ? WHERE id = ?", seriesId, position, nowMs(), pubId)
            listOfNotNull(before.seriesId, seriesId).distinct().forEach { update("UPDATE series SET updated_at = ? WHERE id = ?", nowMs(), it) }
        }
        reindex(pubId)
        listener.updated(pubId, setOf("metadata"))
    }

    private fun touchSeriesOf(c: Connection, pubId: String) =
        c.update("UPDATE series SET updated_at = ? WHERE id = (SELECT series_id FROM publications WHERE id = ?)", nowMs(), pubId)

    fun seriesCoverFile(seriesId: String, thumb: Boolean) = File(config.coversDir, if (thumb) "$seriesId-thumb.jpg" else "$seriesId.jpg")

    /** Custom series cover, or the first volume's cover (spec 4.9). */
    fun seriesCover(seriesId: String, thumb: Boolean): File? {
        val s = series(seriesId) ?: return null
        if (s.customCover) return seriesCoverFile(seriesId, thumb).takeIf { it.exists() }
        return volumes(seriesId).firstOrNull { it.hasCover }?.let { coverFile(it.id, thumb) }?.takeIf { it.exists() }
    }

    fun setSeriesCover(seriesId: String, bytes: ByteArray) {
        val img = Media.decode(bytes) ?: throw IllegalArgumentException("Imagem de capa inválida. Use JPEG, PNG ou WebP.")
        ImageIO.write(scale(img, 1200), "jpg", seriesCoverFile(seriesId, false))
        ImageIO.write(scale(img, 360), "jpg", seriesCoverFile(seriesId, true))
        db.tx { update("UPDATE series SET custom_cover = 1, updated_at = ? WHERE id = ?", nowMs(), seriesId) }
    }

    fun removeSeriesCover(seriesId: String) {
        seriesCoverFile(seriesId, false).delete()
        seriesCoverFile(seriesId, true).delete()
        db.tx { update("UPDATE series SET custom_cover = 0, updated_at = ? WHERE id = ?", nowMs(), seriesId) }
    }

    // ------------------------------------------------------------ search keys

    /** Recomputes the sort and search columns of a publication. */
    fun reindex(pubId: String) {
        val p = get(pubId) ?: return
        val authorsFold = p.authors.joinToString("\u0001", "\u0001", "\u0001") { fold(it.name) }
        val search = listOfNotNull(p.title, p.subtitle, p.seriesName, *p.authors.map { it.name }.toTypedArray(), *p.identifiers.map { it.value }.toTypedArray())
            .joinToString("\u0001") { fold(it) }
        db.tx {
            update("UPDATE publications SET title_sort = ?, search_fold = ?, authors_fold = ? WHERE id = ?", naturalKey(p.title), search, authorsFold, pubId)
        }
    }

    /** One-time upgrade of a 0.1 database: series objects, normalized identifiers and search keys (spec 15.2). */
    private fun migrateTo02() {
        log.info("Atualizando o banco para o PDSL 0.2…")
        val rows = db.tx {
            query("SELECT id, series_name, language, identifiers_json FROM publications") {
                listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4))
            }
        }
        rows.forEach { (id, seriesName, language, idsJson) ->
            val ids = Identifiers.lenient(json.decodeFromString(identifiersSer, idsJson!!))
            val seriesId = seriesName?.trim()?.takeIf { it.isNotEmpty() }?.let { findOrCreateSeries(it, language) }
            db.tx { update("UPDATE publications SET identifiers_json = ?, series_id = ? WHERE id = ?", json.encodeToString(identifiersSer, ids), seriesId, id) }
            reindex(id!!)
        }
        log.info("Banco atualizado: {} publicações reindexadas.", rows.size)
    }

    private fun likeEscape(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    // ------------------------------------------------------------ collections

    fun collections(): List<Collection> = db.tx {
        query(
            "SELECT c.*, (SELECT COUNT(*) FROM publication_collections pc WHERE pc.collection_id = c.id) AS n FROM collections c ORDER BY c.title COLLATE NOCASE",
        ) { Collection(it.getString("id"), it.getString("slug"), it.getString("title"), it.getInt("n")) }
    }

    fun collectionBySlug(slug: String): Collection? = collections().firstOrNull { it.slug == slug }

    fun collectionIdsOf(pubId: String): Set<String> =
        db.tx { query("SELECT collection_id FROM publication_collections WHERE publication_id = ?", pubId) { it.getString(1) }.toSet() }

    fun createCollection(title: String): Collection {
        val t = title.trim()
        require(t.isNotEmpty()) { "Informe o nome da coleção." }
        return db.tx {
            val base = slugify(t)
            var slug = base
            var n = 2
            while (query("SELECT 1 FROM collections WHERE slug = ?", slug) { 1 }.isNotEmpty()) slug = "$base-${n++}"
            val c = Collection(newId("col"), slug, t)
            update("INSERT INTO collections (id, slug, title) VALUES (?, ?, ?)", c.id, c.slug, c.title)
            c
        }
    }

    fun renameCollection(id: String, title: String) = db.tx { update("UPDATE collections SET title = ? WHERE id = ?", title.trim(), id) }

    fun deleteCollection(id: String) = db.tx { update("DELETE FROM collections WHERE id = ?", id) }

    fun setCollections(pubId: String, ids: Set<String>) = db.tx {
        update("DELETE FROM publication_collections WHERE publication_id = ?", pubId)
        ids.forEach { update("INSERT OR IGNORE INTO publication_collections (publication_id, collection_id) VALUES (?, ?)", pubId, it) }
    }


    // ------------------------------------------------------------ writing

    fun createPublication(meta: PubMeta): String {
        val id = newId("pub")
        val now = nowMs()
        db.tx { update("INSERT INTO publications (id, title, added_at, updated_at) VALUES (?, ?, ?, ?)", id, meta.title, now, now) }
        writeMeta(id, meta, touch = false)
        listener.added(id)
        return id
    }

    /** Admin edit of the metadata. Generates a `metadata` catalog change when something changed. */
    fun updateMeta(id: String, m: PubMeta) {
        val before = get(id) ?: return
        writeMeta(id, m, touch = true)
        val after = get(id) ?: return
        if (before.copy(updatedAt = 0) != after.copy(updatedAt = 0)) listener.updated(id, setOf("metadata"))
    }

    private fun writeMeta(id: String, m: PubMeta, touch: Boolean) {
        val oldSeries = db.tx { query("SELECT series_id FROM publications WHERE id = ?", id) { it.getString(1) }.firstOrNull() }
        db.tx {
            update(
                """UPDATE publications SET title = ?, subtitle = ?, authors_json = ?, series_id = ?, series_position = ?, language = ?,
                   publisher = ?, published = ?, description = ?, subjects_json = ?, identifiers_json = ?, reading_direction = ?, layout = ?
                   ${if (touch) ", updated_at = ?" else ""} WHERE id = ?""",
                m.title.trim().ifEmpty { "Sem título" }, m.subtitle.nz(),
                json.encodeToString(authorsSer, m.authors), m.seriesId, m.seriesPosition, m.language.nz(),
                m.publisher.nz(), m.published.nz(), m.description.nz(),
                json.encodeToString(stringsSer, m.subjects), json.encodeToString(identifiersSer, m.identifiers.distinct()),
                m.readingDirection.takeIf { it in setOf("ltr", "rtl", "ttb") } ?: "ltr",
                m.layout.takeIf { it in setOf("reflowable", "fixed") } ?: "reflowable",
                *(if (touch) arrayOf<Any?>(nowMs(), id) else arrayOf<Any?>(id)),
            )
            listOfNotNull(oldSeries, m.seriesId).distinct().forEach { update("UPDATE series SET updated_at = ? WHERE id = ?", nowMs(), it) }
        }
        reindex(id)
    }

    private fun String?.nz() = this?.trim()?.takeIf { it.isNotEmpty() }

    private fun touch(c: Connection, pubId: String) = c.update("UPDATE publications SET updated_at = ? WHERE id = ?", nowMs(), pubId)

    /**
     * Adds a file to a publication, moving [source] into the library. When [part] is given the file is a part of
     * a sequence (spec 4.5, form B). Throws IllegalArgumentException with a user-facing message on invalid input.
     */
    fun addFile(pubId: String, source: File, originalName: String, part: PartDto? = null, info: MediaInfo? = null, move: Boolean = true): FileRec {
        val mediaType = MediaTypes.fromFileName(originalName)
            ?: throw IllegalArgumentException("Formato não suportado: $originalName. Use EPUB, PDF, CBZ ou CBR.")
        val analyzed = info ?: try {
            Media.analyze(source, mediaType)
        } catch (e: MediaException) {
            throw IllegalArgumentException("$originalName: ${e.message}")
        }
        val existing = get(pubId)?.files ?: throw IllegalArgumentException("Publicação inexistente.")
        val sameType = existing.filter { it.mediaType == mediaType }
        if (part == null && sameType.isNotEmpty()) {
            throw IllegalArgumentException(
                "A publicação já tem um arquivo ${MediaTypes.label(mediaType)}. Para capítulos, adicione como parte; para trocar o arquivo, remova o anterior.",
            )
        }
        if (part != null && sameType.any { it.partIndex == null }) {
            throw IllegalArgumentException("A publicação já tem um ${MediaTypes.label(mediaType)} inteiro; não é possível misturar com partes (spec 4.5).")
        }
        val index = part?.let { p -> if (sameType.any { it.partIndex == p.index }) (sameType.maxOf { it.partIndex ?: 0 } + 1) else p.index }
        val id = newId("file")
        val rel = "$pubId/$id.${MediaTypes.extension(mediaType)}"
        val target = File(config.libraryDir, rel)
        target.parentFile.mkdirs()
        if (move) Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        else Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val rec = FileRec(
            id, pubId, mediaType, rel, originalName, target.length(), analyzed.pages, sha256Hex(target),
            index, part?.number, part?.title, analyzed.chapters, nowMs(),
        )
        db.tx {
            update(
                """INSERT INTO files (id, publication_id, media_type, path, original_name, size, pages, sha256, part_index, part_number, part_title, chapters_json, added_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                rec.id, rec.publicationId, rec.mediaType, rec.path, rec.originalName, rec.size, rec.pages, rec.sha256,
                rec.partIndex, rec.partNumber, rec.partTitle, rec.chapters?.let { json.encodeToString(chaptersSer, it) }, rec.addedAt,
            )
            if (mediaType != MediaTypes.EPUB) update("UPDATE publications SET layout = 'fixed' WHERE id = ?", pubId)
            touch(this, pubId)
            touchSeriesOf(this, pubId)
        }
        listener.updated(pubId, setOf("files"), listOfNotNull(rec.partIndex?.let { NewPart(rec.id, rec.mediaType, PartDto(it, rec.partNumber, rec.partTitle)) }))
        if (get(pubId)?.hasCover == false) generateCover(pubId)
        return rec
    }

    fun updateFile(fileId: String, partIndex: Int?, partNumber: Double?, partTitle: String?, chapters: List<Chapter>?) {
        val f = file(fileId) ?: return
        db.tx {
            if (f.partIndex != null) {
                val idx = partIndex ?: f.partIndex
                val clash = query(
                    "SELECT 1 FROM files WHERE publication_id = ? AND media_type = ? AND part_index = ? AND id <> ?",
                    f.publicationId, f.mediaType, idx, f.id,
                ) { 1 }.isNotEmpty()
                if (clash) throw IllegalArgumentException("Já existe outra parte ${MediaTypes.label(f.mediaType)} com índice $idx.")
                if (idx < 1) throw IllegalArgumentException("O índice da parte começa em 1.")
                update("UPDATE files SET part_index = ?, part_number = ?, part_title = ? WHERE id = ?", idx, partNumber, partTitle?.trim()?.ifEmpty { null }, f.id)
            }
            update("UPDATE files SET chapters_json = ? WHERE id = ?", chapters?.takeIf { it.isNotEmpty() }?.let { json.encodeToString(chaptersSer, it) }, f.id)
            touch(this, f.publicationId)
        }
        val after = file(fileId)
        if (after != f) listener.updated(f.publicationId, setOf("files"))
    }

    fun deleteFile(fileId: String) {
        val f = file(fileId) ?: return
        db.tx {
            update("DELETE FROM files WHERE id = ?", fileId)
            touch(this, f.publicationId)
            touchSeriesOf(this, f.publicationId)
        }
        fileOnDisk(f).delete()
        listener.updated(f.publicationId, setOf("files"))
    }

    fun deletePublication(id: String) {
        val p = get(id) ?: return
        db.tx {
            touchSeriesOf(this, id)
            update("DELETE FROM publications WHERE id = ?", id)
        }
        p.files.forEach { fileOnDisk(it).delete() }
        File(config.libraryDir, id).delete()
        coverFile(id, false).delete()
        coverFile(id, true).delete()
        listener.removed(id)
    }

    /**
     * Creates a publication from uploaded or imported files. Metadata comes from the first file, then [title] and
     * [readingDirection] override it when given.
     */
    fun createFromFiles(
        files: List<Pair<File, String>>,
        mode: FileMode,
        title: String? = null,
        readingDirection: String? = null,
        move: Boolean = true,
    ): String {
        require(files.isNotEmpty()) { "Envie pelo menos um arquivo." }
        val sorted = files.sortedWith(compareBy(NaturalOrder) { it.second })
        val analyzed = sorted.map { (f, name) ->
            val mt = MediaTypes.fromFileName(name) ?: throw IllegalArgumentException("Formato não suportado: $name. Use EPUB, PDF, CBZ ou CBR.")
            try {
                Triple(f, name, Media.analyze(f, mt))
            } catch (e: MediaException) {
                throw IllegalArgumentException("$name: ${e.message}")
            }
        }
        if (mode == FileMode.ALTERNATIVES) {
            val dup = analyzed.groupBy { it.third.mediaType }.filter { it.value.size > 1 }.keys.firstOrNull()
            if (dup != null) throw IllegalArgumentException("Há mais de um arquivo ${MediaTypes.label(dup)}. Para capítulos, escolha \"um arquivo por capítulo\".")
        }
        val m = analyzed.first().third.meta
        val fallbackTitle = sorted.first().second.substringBeforeLast('.').replace('_', ' ')
        val pubTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: (if (mode == FileMode.PARTS) m.seriesName else null) ?: m.title ?: fallbackTitle
        // A whole manga in parts is its own reading sequence: only link it to a series when it is one volume of it.
        val seriesId = m.seriesName?.trim()?.takeIf { it.isNotEmpty() && (mode == FileMode.ALTERNATIVES || it != pubTitle) }
            ?.let { findOrCreateSeries(it, m.language) }
        val meta = PubMeta(
            title = pubTitle,
            subtitle = m.subtitle,
            authors = m.authors,
            seriesId = seriesId,
            seriesPosition = if (mode == FileMode.PARTS) null else m.seriesPosition,
            language = m.language,
            publisher = m.publisher,
            published = m.published,
            description = m.description,
            subjects = m.subjects,
            identifiers = Identifiers.lenient(m.identifiers),
            readingDirection = readingDirection?.takeIf { it in setOf("ltr", "rtl", "ttb") } ?: m.readingDirection ?: "ltr",
            layout = if (analyzed.all { it.third.mediaType == MediaTypes.EPUB }) (m.layout ?: "reflowable") else "fixed",
        )
        val pubId = createPublication(meta)
        try {
            val counters = HashMap<String, Int>()
            analyzed.forEach { (f, name, info) ->
                val part = if (mode == FileMode.PARTS) {
                    val idx = counters.merge(info.mediaType, 1, Int::plus)!!
                    PartDto(idx, guessNumber(name), info.meta.title?.takeIf { it != meta.title })
                } else null
                addFile(pubId, f, name, part, info, move)
            }
        } catch (e: Exception) {
            deletePublication(pubId)
            throw e
        }
        return pubId
    }

    // ------------------------------------------------------------ covers (spec 4.7)

    fun coverFile(pubId: String, thumb: Boolean) = File(config.coversDir, if (thumb) "$pubId-thumb.jpg" else "$pubId.jpg")

    fun generateCover(pubId: String): Boolean {
        val p = get(pubId) ?: return false
        val ordered = p.files.sortedWith(compareBy({ it.partIndex ?: 0 }, { if (it.mediaType == MediaTypes.EPUB) 0 else 1 }))
        for (f in ordered) {
            val img = Media.coverImage(fileOnDisk(f), f.mediaType) ?: continue
            saveCover(pubId, img, custom = false)
            return true
        }
        return false
    }

    fun setCustomCover(pubId: String, bytes: ByteArray) {
        val img = Media.decode(bytes) ?: throw IllegalArgumentException("Imagem de capa inválida. Use JPEG, PNG ou WebP.")
        saveCover(pubId, img, custom = true)
    }

    fun removeCustomCover(pubId: String) {
        db.tx { update("UPDATE publications SET has_cover = 0, custom_cover = 0 WHERE id = ?", pubId) }
        coverFile(pubId, false).delete()
        coverFile(pubId, true).delete()
        generateCover(pubId)
    }

    private fun saveCover(pubId: String, img: BufferedImage, custom: Boolean) {
        ImageIO.write(scale(img, 1200), "jpg", coverFile(pubId, false))
        ImageIO.write(scale(img, 360), "jpg", coverFile(pubId, true))
        db.tx {
            update("UPDATE publications SET has_cover = 1, custom_cover = ?, updated_at = ? WHERE id = ?", custom, nowMs(), pubId)
            touchSeriesOf(this, pubId)
        }
        listener.updated(pubId, setOf("cover"))
    }

    private fun scale(src: BufferedImage, maxHeight: Int): BufferedImage {
        val ratio = minOf(1.0, maxHeight.toDouble() / src.height)
        val w = maxOf(1, (src.width * ratio).toInt())
        val h = maxOf(1, (src.height * ratio).toInt())
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.color = java.awt.Color.WHITE
        g.fillRect(0, 0, w, h)
        g.drawImage(src, 0, 0, w, h, null)
        g.dispose()
        return out
    }

    // ------------------------------------------------------------ import folder

    private fun supported(f: File) = f.isFile && !f.name.startsWith('.') && MediaTypes.fromFileName(f.name) != null

    fun importCandidates(): List<ImportCandidate> {
        val dir = config.importDir ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        val imported = db.tx { query("SELECT source, publication_id FROM imports") { it.getString(1) to it.getString(2) }.toMap() }
        return (dir.listFiles() ?: emptyArray()).filter { !it.name.startsWith('.') }.mapNotNull { f ->
            when {
                f.isDirectory -> {
                    val files = f.walkTopDown().filter(::supported).map { it.relativeTo(f).path }.sortedWith(NaturalOrder).toList()
                    if (files.isEmpty()) null else ImportCandidate(f.name, true, files, imported[f.name])
                }
                supported(f) -> ImportCandidate(f.name, false, listOf(f.name), imported[f.name])
                else -> null
            }
        }.sortedWith(compareBy(NaturalOrder) { it.path })
    }

    /**
     * Imports a top-level entry of the import folder. A file becomes one publication; a folder becomes one publication
     * with one part per file (manga/comic chapters, spec 4.5 form B). Files are copied, so the import folder stays intact.
     */
    fun importEntry(name: String, readingDirection: String?): String {
        val dir = config.importDir ?: throw IllegalArgumentException("Pasta de importação não configurada.")
        val entry = File(dir, name).canonicalFile
        if (entry.parentFile != dir.canonicalFile || !entry.exists()) throw IllegalArgumentException("Item inexistente na pasta de importação.")
        val pubId = if (entry.isDirectory) {
            val files = entry.walkTopDown().filter(::supported).map { it to it.name }.toList()
            createFromFiles(files, FileMode.PARTS, title = entry.name, readingDirection = readingDirection, move = false)
        } else {
            createFromFiles(listOf(entry to entry.name), FileMode.ALTERNATIVES, readingDirection = readingDirection, move = false)
        }
        db.tx { update("INSERT OR REPLACE INTO imports (source, publication_id, imported_at) VALUES (?, ?, ?)", name, pubId, nowMs()) }
        log.info("Importado '{}' como {}", name, pubId)
        return pubId
    }

    init {
        // Last in the class: the migration uses properties that must be initialized first.
        if (db.previousVersion == 1) migrateTo02()
    }

    companion object {
        val SERIES_STATUS = listOf("ongoing", "completed", "hiatus", "cancelled")

        /** Publication orders (spec 4.3), each ending with the id so the order is total. */
        val SORTS = mapOf(
            "title" to Keyset(listOf("p.title_sort", "p.id")),
            "added" to Keyset(listOf("p.added_at", "p.id"), desc = true),
            "published" to Keyset(listOf("COALESCE(p.published, '')", "p.id"), desc = true),
            "series" to Keyset(
                listOf("(p.series_id IS NULL)", "COALESCE(s.name_sort, '')", "COALESCE(s.id, '')", "COALESCE(p.series_position, 1e18)", "p.title_sort", "p.id"),
            ),
        )

        /** Volumes of a series (spec 4.9): position, no position last, then natural title, addedAt and id. */
        val SERIES_ORDER = Keyset(listOf("(p.series_position IS NULL)", "COALESCE(p.series_position, 0)", "p.title_sort", "p.added_at", "p.id"))
    }
}
