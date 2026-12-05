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
        series = seriesName?.let { SeriesDto(it, seriesPosition) },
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

/** Editable metadata of a publication (admin form). */
data class PubMeta(
    val title: String,
    val subtitle: String? = null,
    val authors: List<Author> = emptyList(),
    val seriesName: String? = null,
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

/** How several uploaded files relate to each other. */
enum class FileMode { ALTERNATIVES, PARTS }

data class ImportCandidate(val path: String, val isDir: Boolean, val files: List<String>, val importedAs: String?)

class Library(private val db: Db, private val config: Config) {
    private val log = LoggerFactory.getLogger(Library::class.java)
    private val authorsSer = ListSerializer(Author.serializer())
    private val identifiersSer = ListSerializer(Identifier.serializer())
    private val stringsSer = ListSerializer(kotlinx.serialization.serializer<String>())
    private val chaptersSer = ListSerializer(Chapter.serializer())

    init {
        config.libraryDir.mkdirs()
        config.coversDir.mkdirs()
        config.tmpDir.mkdirs()
    }

    // ------------------------------------------------------------ reading

    private fun pubOf(rs: ResultSet) = Pub(
        id = rs.getString("id"),
        title = rs.getString("title"),
        subtitle = rs.getString("subtitle"),
        authors = json.decodeFromString(authorsSer, rs.getString("authors_json")),
        seriesName = rs.getString("series_name"),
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

    fun get(id: String): Pub? = db.tx { withFiles(query("SELECT * FROM publications WHERE id = ?", id, map = ::pubOf)).firstOrNull() }

    fun file(id: String): FileRec? = db.tx { query("SELECT * FROM files WHERE id = ?", id, map = ::fileOf).firstOrNull() }

    fun fileOnDisk(f: FileRec) = File(config.libraryDir, f.path)

    fun count(): Int = db.tx { query("SELECT COUNT(*) FROM publications") { it.getInt(1) }.first() }

    /** Fetches limit + 1 rows so callers can tell whether there is a next page. */
    fun recent(offset: Int, limit: Int): List<Pub> = db.tx {
        withFiles(query("SELECT * FROM publications ORDER BY added_at DESC, id LIMIT ? OFFSET ?", limit + 1, offset, map = ::pubOf))
    }

    fun reading(userId: String, offset: Int, limit: Int): List<Pub> = db.tx {
        withFiles(
            query(
                "SELECT p.* FROM publications p JOIN progress g ON g.publication_id = p.id WHERE g.user_id = ? ORDER BY g.read_at DESC, p.id LIMIT ? OFFSET ?",
                userId, limit + 1, offset, map = ::pubOf,
            ),
        )
    }

    fun inCollection(collectionId: String, offset: Int, limit: Int): List<Pub> = db.tx {
        withFiles(
            query(
                """SELECT p.* FROM publications p JOIN publication_collections pc ON pc.publication_id = p.id
                   WHERE pc.collection_id = ? ORDER BY p.series_name COLLATE NOCASE, p.series_position, p.title COLLATE NOCASE, p.id LIMIT ? OFFSET ?""",
                collectionId, limit + 1, offset, map = ::pubOf,
            ),
        )
    }

    fun search(q: String?, author: String?, series: String?, language: String?, format: String?, offset: Int, limit: Int): List<Pub> {
        val where = ArrayList<String>()
        val args = ArrayList<Any?>()
        fun like(s: String) = "%" + s.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        q?.trim()?.takeIf { it.isNotEmpty() }?.split(Regex("\\s+"))?.forEach { term ->
            where += "(title LIKE ? ESCAPE '\\' OR subtitle LIKE ? ESCAPE '\\' OR series_name LIKE ? ESCAPE '\\' OR authors_json LIKE ? ESCAPE '\\')"
            repeat(4) { args += like(term) }
        }
        author?.takeIf { it.isNotBlank() }?.let {
            // Exact author name inside the JSON array.
            where += "authors_json LIKE ? ESCAPE '\\'"
            args += like("\"name\":" + json.encodeToString(kotlinx.serialization.serializer<String>(), it.trim()))
        }
        series?.takeIf { it.isNotBlank() }?.let { where += "series_name = ? COLLATE NOCASE"; args += it.trim() }
        language?.takeIf { it.isNotBlank() }?.let { where += "(language = ? COLLATE NOCASE OR language LIKE ?)"; args += it.trim(); args += it.trim() + "-%" }
        format?.takeIf { it.isNotBlank() }?.let { where += "EXISTS (SELECT 1 FROM files f WHERE f.publication_id = publications.id AND f.media_type = ?)"; args += it.trim() }
        val order = if (series != null) "series_position, title COLLATE NOCASE" else "title COLLATE NOCASE, series_position"
        val sql = "SELECT * FROM publications" + (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) +
            " ORDER BY $order, id LIMIT ? OFFSET ?"
        args += limit + 1
        args += offset
        return db.tx { withFiles(query(sql, *args.toTypedArray(), map = ::pubOf)) }
    }

    fun allForAdmin(q: String?): List<Pub> = if (q.isNullOrBlank()) {
        db.tx { withFiles(query("SELECT * FROM publications ORDER BY added_at DESC", map = ::pubOf)) }
    } else search(q, null, null, null, null, 0, 10_000)

    /** (name, count) of every author, alphabetically. */
    fun authors(): List<Pair<String, Int>> = db.tx {
        query("SELECT authors_json FROM publications") { json.decodeFromString(authorsSer, it.getString(1)) }
    }.flatten().groupingBy { it.name }.eachCount().toList().sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first })

    fun series(): List<Pair<String, Int>> = db.tx {
        query("SELECT series_name, COUNT(*) FROM publications WHERE series_name IS NOT NULL AND series_name <> '' GROUP BY series_name COLLATE NOCASE ORDER BY series_name COLLATE NOCASE") {
            it.getString(1) to it.getInt(2)
        }
    }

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
        db.tx {
            update(
                """INSERT INTO publications (id, title, added_at, updated_at) VALUES (?, ?, ?, ?)""",
                id, meta.title, now, now,
            )
        }
        updateMeta(id, meta, touch = false)
        return id
    }

    fun updateMeta(id: String, m: PubMeta, touch: Boolean = true) = db.tx {
        update(
            """UPDATE publications SET title = ?, subtitle = ?, authors_json = ?, series_name = ?, series_position = ?, language = ?,
               publisher = ?, published = ?, description = ?, subjects_json = ?, identifiers_json = ?, reading_direction = ?, layout = ?
               ${if (touch) ", updated_at = ?" else ""} WHERE id = ?""",
            m.title.trim().ifEmpty { "Sem título" }, m.subtitle.nz(),
            json.encodeToString(authorsSer, m.authors), m.seriesName.nz(), m.seriesPosition, m.language.nz(),
            m.publisher.nz(), m.published.nz(), m.description.nz(),
            json.encodeToString(stringsSer, m.subjects), json.encodeToString(identifiersSer, m.identifiers),
            m.readingDirection.takeIf { it in setOf("ltr", "rtl", "ttb") } ?: "ltr",
            m.layout.takeIf { it in setOf("reflowable", "fixed") } ?: "reflowable",
            *(if (touch) arrayOf<Any?>(nowMs(), id) else arrayOf<Any?>(id)),
        )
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
        }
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
    }

    fun deleteFile(fileId: String) {
        val f = file(fileId) ?: return
        db.tx {
            update("DELETE FROM files WHERE id = ?", fileId)
            touch(this, f.publicationId)
        }
        fileOnDisk(f).delete()
    }

    fun deletePublication(id: String) {
        val p = get(id) ?: return
        db.tx { update("DELETE FROM publications WHERE id = ?", id) }
        p.files.forEach { fileOnDisk(it).delete() }
        File(config.libraryDir, id).delete()
        coverFile(id, false).delete()
        coverFile(id, true).delete()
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
        val meta = PubMeta(
            title = title?.trim()?.takeIf { it.isNotEmpty() } ?: (if (mode == FileMode.PARTS) m.seriesName else null) ?: m.title ?: fallbackTitle,
            subtitle = m.subtitle,
            authors = m.authors,
            seriesName = m.seriesName,
            seriesPosition = if (mode == FileMode.PARTS) null else m.seriesPosition,
            language = m.language,
            publisher = m.publisher,
            published = m.published,
            description = m.description,
            subjects = m.subjects,
            identifiers = m.identifiers,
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
        db.tx { update("UPDATE publications SET has_cover = 1, custom_cover = ?, updated_at = ? WHERE id = ?", custom, nowMs(), pubId) }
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
}
