package dev.pdsl.server

import com.github.junrar.Archive
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Metadata the server could read from inside a file, used to prefill a new publication. */
data class ExtractedMeta(
    val title: String? = null,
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
    val readingDirection: String? = null,
    val layout: String? = null,
)

data class MediaInfo(
    val mediaType: String,
    val pages: Int?,
    val chapters: List<Chapter>?,
    val meta: ExtractedMeta,
)

class MediaException(message: String, cause: Throwable? = null) : Exception(message, cause)

object Media {
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif")

    fun analyze(file: File, mediaType: String): MediaInfo = try {
        when (mediaType) {
            MediaTypes.PDF -> analyzePdf(file)
            MediaTypes.CBZ -> analyzeComic(file, mediaType, ZipComic(file))
            MediaTypes.CBR -> analyzeComic(file, mediaType, RarComic(file))
            MediaTypes.EPUB -> analyzeEpub(file)
            else -> throw MediaException("Formato não suportado: $mediaType")
        }
    } catch (e: MediaException) {
        throw e
    } catch (e: Exception) {
        throw MediaException("Não foi possível ler o arquivo (${e.javaClass.simpleName}: ${e.message})", e)
    }

    /** First page / cover image of the file, or null if it cannot be produced. */
    fun coverImage(file: File, mediaType: String): BufferedImage? = try {
        when (mediaType) {
            MediaTypes.PDF -> Loader.loadPDF(file).use { doc ->
                if (doc.numberOfPages == 0) null else {
                    val box = doc.getPage(0).mediaBox
                    val scale = (1000f / box.width).coerceIn(0.2f, 4f)
                    PDFRenderer(doc).renderImage(0, scale, ImageType.RGB)
                }
            }
            MediaTypes.CBZ -> ZipComic(file).use { c -> c.pagePaths().firstOrNull()?.let { decode(c.read(it)) } }
            MediaTypes.CBR -> RarComic(file).use { c -> c.pagePaths().firstOrNull()?.let { decode(c.read(it)) } }
            MediaTypes.EPUB -> epubCover(file)?.let(::decode)
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    fun decode(bytes: ByteArray): BufferedImage? = try {
        ImageIO.read(ByteArrayInputStream(bytes))
    } catch (_: Exception) {
        null
    }

    // ---------------------------------------------------------------- PDF

    private fun analyzePdf(file: File): MediaInfo = Loader.loadPDF(file).use { doc ->
        val info = doc.documentInformation
        val meta = ExtractedMeta(
            title = info?.title?.trim()?.takeIf { it.isNotEmpty() },
            authors = info?.author?.split(';', '&')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map { Author(it, "author") } ?: emptyList(),
            description = info?.subject?.trim()?.takeIf { it.isNotEmpty() },
            subjects = info?.keywords?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
            layout = "fixed",
        )
        MediaInfo(MediaTypes.PDF, doc.numberOfPages, pdfChapters(doc), meta)
    }

    private fun pdfChapters(doc: PDDocument): List<Chapter>? {
        val outline = doc.documentCatalog?.documentOutline ?: return null
        var items = outline.children().toList()
        // A single top-level entry (e.g. the book title) wrapping the real chapters: use its children.
        if (items.size == 1 && items[0].hasChildren()) items = items[0].children().toList()
        val pages = doc.pages
        val chapters = items.mapNotNull { item: PDOutlineItem ->
            val page = try { item.findDestinationPage(doc) } catch (_: Exception) { null } ?: return@mapNotNull null
            val index = pages.indexOf(page)
            if (index < 0) null else Chapter(title = item.title?.trim(), page = index + 1)
        }.sortedBy { it.page }
        return chapters.ifEmpty { null }
    }

    // ---------------------------------------------------------------- CBZ / CBR

    private interface Comic : AutoCloseable {
        fun entries(): List<String>
        fun read(path: String): ByteArray

        /** Page order per spec 5.1. */
        fun pagePaths(): List<String> = entries().filter { isPage(it) }.sortedWith(NaturalOrder)
    }

    private fun isPage(path: String): Boolean {
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        if (segments.any { it.startsWith('.') || it == "__MACOSX" }) return false
        return segments.last().substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
    }

    private class ZipComic(file: File) : Comic {
        private val zip: ZipFile = try {
            ZipFile(file, Charsets.UTF_8).also { z -> z.entries().toList() }
        } catch (_: IllegalArgumentException) {
            ZipFile(file, Charset.forName("CP437"))
        }

        override fun entries() = zip.entries().toList().filter { !it.isDirectory }.map { it.name.replace('\\', '/') }
        override fun read(path: String): ByteArray {
            val entry = zip.getEntry(path) ?: zip.getEntry(path.replace('/', '\\')) ?: throw MediaException("Entrada ausente: $path")
            return zip.getInputStream(entry).use { it.readBytes() }
        }
        override fun close() = zip.close()
    }

    private class RarComic(file: File) : Comic {
        private val archive: Archive = try {
            Archive(file)
        } catch (e: Exception) {
            throw MediaException(
                "Não foi possível abrir o CBR. Arquivos RAR5 ou com senha não são suportados; converta para CBZ. (${e.javaClass.simpleName})", e,
            )
        }
        private val headers = archive.fileHeaders.filter { !it.isDirectory }
        private fun name(h: com.github.junrar.rarfile.FileHeader) = h.fileName.replace('\\', '/')

        override fun entries() = headers.map(::name)
        override fun read(path: String): ByteArray {
            val h = headers.firstOrNull { name(it) == path } ?: throw MediaException("Entrada ausente: $path")
            val out = ByteArrayOutputStream()
            archive.extractFile(h, out)
            return out.toByteArray()
        }
        override fun close() = archive.close()
    }

    private fun analyzeComic(file: File, mediaType: String, comic: Comic): MediaInfo = comic.use { c ->
        val pages = c.pagePaths()
        if (pages.isEmpty()) throw MediaException("O arquivo não contém imagens de página.")
        val comicInfo = c.entries().firstOrNull { it.substringAfterLast('/').equals("ComicInfo.xml", ignoreCase = true) }
        val meta = comicInfo?.let { runCatching { parseComicInfo(c.read(it)) }.getOrNull() } ?: ExtractedMeta(layout = "fixed")
        MediaInfo(mediaType, pages.size, null, meta)
    }

    private fun parseComicInfo(bytes: ByteArray): ExtractedMeta {
        val doc = parseXml(bytes)
        val root = doc.documentElement
        fun field(name: String) = childText(root, name)
        val number = field("Number")?.replace(',', '.')?.toDoubleOrNull()
        val volume = field("Volume")?.toDoubleOrNull()
        val year = field("Year")?.toIntOrNull()
        val month = field("Month")?.toIntOrNull()
        val day = field("Day")?.toIntOrNull()
        val published = when {
            year == null -> null
            month == null -> "%04d".format(year)
            day == null -> "%04d-%02d".format(year, month)
            else -> "%04d-%02d-%02d".format(year, month, day)
        }
        val authors = buildList {
            field("Writer")?.split(',')?.forEach { add(Author(it.trim(), "author")) }
            field("Penciller")?.split(',')?.forEach { add(Author(it.trim(), "illustrator")) }
        }.filter { it.name.isNotEmpty() }.distinctBy { it.name }
        val manga = field("Manga")
        return ExtractedMeta(
            title = field("Title"),
            seriesName = field("Series"),
            seriesPosition = volume ?: number,
            language = field("LanguageISO"),
            publisher = field("Publisher"),
            published = published,
            description = field("Summary"),
            subjects = field("Genre")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
            authors = authors,
            readingDirection = if (manga.equals("YesAndRightToLeft", ignoreCase = true)) "rtl" else null,
            layout = "fixed",
        )
    }

    // ---------------------------------------------------------------- EPUB

    private class Epub(val zip: ZipFile, val opfPath: String, val opf: Document) {
        val opfDir = opfPath.substringBeforeLast('/', "")
        fun resolve(href: String) = resolveZipPath(opfDir, href)
    }

    private fun openEpub(file: File): Epub {
        val zip = ZipFile(file)
        try {
            val container = zip.getEntry("META-INF/container.xml") ?: throw MediaException("EPUB sem META-INF/container.xml.")
            val containerDoc = parseXml(zip.getInputStream(container).use { it.readBytes() })
            val rootfile = elements(containerDoc.documentElement, "rootfile").firstOrNull()?.getAttribute("full-path")
                ?: throw MediaException("EPUB sem rootfile.")
            val opfEntry = zip.getEntry(rootfile) ?: throw MediaException("EPUB: OPF ausente ($rootfile).")
            val opf = parseXml(zip.getInputStream(opfEntry).use { it.readBytes() })
            return Epub(zip, rootfile, opf)
        } catch (e: Exception) {
            zip.close()
            throw e
        }
    }

    private fun analyzeEpub(file: File): MediaInfo {
        val epub = openEpub(file)
        epub.zip.use {
            val root = epub.opf.documentElement
            val metadata = elements(root, "metadata").firstOrNull() ?: root
            fun dc(name: String) = elements(metadata, name).mapNotNull { it.textContent?.trim()?.takeIf { t -> t.isNotEmpty() } }
            val metas = elements(metadata, "meta")
            fun metaProp(prop: String) = metas.firstOrNull { it.getAttribute("property") == prop }?.textContent?.trim()
            fun metaName(name: String) = metas.firstOrNull { it.getAttribute("name") == name }?.getAttribute("content")?.trim()

            val spine = elements(root, "spine").firstOrNull()
            val direction = spine?.getAttribute("page-progression-direction")?.takeIf { it == "rtl" }
            val fixed = metaProp("rendition:layout") == "pre-paginated"
            val seriesName = metaName("calibre:series") ?: metas.firstOrNull {
                it.getAttribute("property") == "belongs-to-collection"
            }?.textContent?.trim()
            val seriesPos = metaName("calibre:series_index")?.toDoubleOrNull() ?: metaProp("group-position")?.toDoubleOrNull()
            val identifiers = elements(metadata, "identifier").mapNotNull { el ->
                val v = el.textContent?.trim() ?: return@mapNotNull null
                val scheme = el.getAttributeNS("http://www.idpf.org/2007/opf", "scheme").ifEmpty { null }?.lowercase()
                when {
                    v.startsWith("urn:isbn:", true) -> Identifier("isbn", v.substring(9))
                    v.startsWith("urn:uuid:", true) -> Identifier("uuid", v.substring(9))
                    scheme != null -> Identifier(scheme, v)
                    v.replace("-", "").matches(Regex("97[89]\\d{10}")) -> Identifier("isbn", v.replace("-", ""))
                    else -> null
                }
            }
            val meta = ExtractedMeta(
                title = dc("title").firstOrNull(),
                authors = dc("creator").map { Author(it, "author") },
                language = dc("language").firstOrNull(),
                publisher = dc("publisher").firstOrNull(),
                published = dc("date").firstOrNull()?.take(10),
                description = dc("description").firstOrNull()?.let(::stripTags),
                subjects = dc("subject"),
                identifiers = identifiers.distinct(),
                seriesName = seriesName,
                seriesPosition = seriesPos,
                readingDirection = direction,
                layout = if (fixed) "fixed" else "reflowable",
            )
            return MediaInfo(MediaTypes.EPUB, null, epubChapters(epub), meta)
        }
    }

    private fun manifest(epub: Epub): List<Element> =
        elements(epub.opf.documentElement, "manifest").firstOrNull()?.let { elements(it, "item") } ?: emptyList()

    /** Chapters from the EPUB 3 nav document, or from the EPUB 2 NCX. hrefs are paths from the zip root, without fragment. */
    private fun epubChapters(epub: Epub): List<Chapter>? {
        val items = manifest(epub)
        val nav = items.firstOrNull { it.getAttribute("properties").split(' ').contains("nav") }
        val fromNav = nav?.let { item ->
            runCatching {
                val path = epub.resolve(item.getAttribute("href"))
                val bytes = epub.zip.getInputStream(epub.zip.getEntry(path) ?: return@runCatching null).use { it.readBytes() }
                val navDir = path.substringBeforeLast('/', "")
                navLinks(bytes).map { (href, title) -> Chapter(title = title, href = resolveZipPath(navDir, href)) }
            }.getOrNull()
        }
        val chapters = fromNav?.takeIf { it.isNotEmpty() } ?: run {
            val spine = elements(epub.opf.documentElement, "spine").firstOrNull()
            val ncxId = spine?.getAttribute("toc")
            val ncx = items.firstOrNull { it.getAttribute("id") == ncxId } ?: items.firstOrNull { it.getAttribute("media-type") == "application/x-dtbncx+xml" }
            ncx?.let { item ->
                runCatching {
                    val path = epub.resolve(item.getAttribute("href"))
                    val doc = parseXml(epub.zip.getInputStream(epub.zip.getEntry(path) ?: return@runCatching null).use { it.readBytes() })
                    val ncxDir = path.substringBeforeLast('/', "")
                    val navMap = elements(doc.documentElement, "navMap").firstOrNull() ?: return@runCatching null
                    elements(navMap, "navPoint").map { np ->
                        val label = elements(np, "text").firstOrNull()?.textContent?.trim()
                        val src = elements(np, "content").firstOrNull()?.getAttribute("src").orEmpty()
                        Chapter(title = label, href = resolveZipPath(ncxDir, src))
                    }
                }.getOrNull()
            }
        } ?: return null
        // One entry per document, in reading order of appearance.
        return chapters.filter { !it.href.isNullOrEmpty() && epub.zip.getEntry(it.href) != null }
            .distinctBy { it.href }
            .ifEmpty { null }
    }

    /** (href, title) pairs from the `toc` nav of an XHTML nav document. Falls back to a regex if the XML does not parse. */
    private fun navLinks(raw: ByteArray): List<Pair<String, String?>> = try {
        // XHTML named entities (&nbsp;…) are undefined without the DTD, which we do not load: make them numeric.
        val bytes = Regex("&(nbsp|copy|mdash|ndash|hellip|laquo|raquo|eacute|aacute|iacute|oacute|uacute|ccedil|atilde|otilde|ecirc|ocirc|acirc|agrave);")
            .replace(raw.toString(Charsets.UTF_8)) { "&#" + (HTML_ENTITIES[it.groupValues[1]] ?: 63) + ";" }.toByteArray()
        val doc = parseXml(bytes)
        val navs = elements(doc.documentElement, "nav")
        val toc = navs.firstOrNull { el ->
            el.getAttributeNS("http://www.idpf.org/2007/ops", "type").split(' ').contains("toc")
        } ?: navs.firstOrNull() ?: throw MediaException("sem nav")
        elements(toc, "a").map { it.getAttribute("href") to it.textContent?.replace('\u00a0', ' ')?.trim()?.replace(Regex("\\s+"), " ") }
    } catch (_: Exception) {
        val html = raw.toString(Charsets.UTF_8)
        val tocStart = Regex("<nav[^>]*toc[^>]*>", RegexOption.IGNORE_CASE).find(html)?.range?.first ?: 0
        val section = html.substring(tocStart).substringBefore("</nav>")
        Regex("<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(section).map { it.groupValues[1] to decodeEntities(stripTags(it.groupValues[2])).trim() }.toList()
    }

    private val HTML_ENTITIES = mapOf(
        "nbsp" to 160, "copy" to 169, "mdash" to 8212, "ndash" to 8211, "hellip" to 8230, "laquo" to 171, "raquo" to 187,
        "eacute" to 233, "aacute" to 225, "iacute" to 237, "oacute" to 243, "uacute" to 250, "ccedil" to 231, "atilde" to 227,
        "otilde" to 245, "ecirc" to 234, "ocirc" to 244, "acirc" to 226, "agrave" to 224,
    )

    private fun decodeEntities(s: String) = Regex("&(#x?[0-9a-fA-F]+|[a-z]+);").replace(s) { m ->
        val e = m.groupValues[1]
        when {
            e.startsWith("#x") -> e.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
            e.startsWith("#") -> e.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) }
            else -> (HTML_ENTITIES[e] ?: mapOf("amp" to 38, "lt" to 60, "gt" to 62, "quot" to 34, "apos" to 39)[e])?.let { String(Character.toChars(it)) }
        } ?: m.value
    }.replace('\u00a0', ' ')

    private fun epubCover(file: File): ByteArray? {
        val epub = openEpub(file)
        epub.zip.use {
            val items = manifest(epub)
            val metas = elements(epub.opf.documentElement, "meta")
            val coverId = metas.firstOrNull { it.getAttribute("name") == "cover" }?.getAttribute("content")
            val item = items.firstOrNull { it.getAttribute("properties").split(' ').contains("cover-image") }
                ?: items.firstOrNull { it.getAttribute("id") == coverId && it.getAttribute("media-type").startsWith("image/") }
                ?: items.firstOrNull { it.getAttribute("media-type").startsWith("image/") && it.getAttribute("href").contains("cover", true) }
                ?: return null
            val entry = epub.zip.getEntry(epub.resolve(item.getAttribute("href"))) ?: return null
            return epub.zip.getInputStream(entry).use { it.readBytes() }
        }
    }

    // ---------------------------------------------------------------- helpers

    fun resolveZipPath(baseDir: String, href: String): String {
        val clean = URLDecoder.decode(href.substringBefore('#').replace("+", "%2B"), Charsets.UTF_8)
        val parts = ArrayList<String>()
        val full = if (clean.startsWith("/")) clean.drop(1) else if (baseDir.isEmpty()) clean else "$baseDir/$clean"
        for (seg in full.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts += seg
            }
        }
        return parts.joinToString("/")
    }

    private fun stripTags(s: String) = s.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()

    private val xmlFactory: DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    }

    private fun parseXml(bytes: ByteArray): Document =
        synchronized(xmlFactory) { xmlFactory.newDocumentBuilder() }.apply { setErrorHandler(null) }.parse(ByteArrayInputStream(bytes))

    /** All descendant elements with the given local name (namespace-agnostic). */
    private fun elements(root: Element, localName: String): List<Element> {
        val out = ArrayList<Element>()
        fun walk(n: Node) {
            var c = n.firstChild
            while (c != null) {
                if (c is Element) {
                    if ((c.localName ?: c.nodeName.substringAfter(':')) == localName) out += c
                    walk(c)
                }
                c = c.nextSibling
            }
        }
        walk(root)
        return out
    }

    private fun childText(root: Element, localName: String): String? =
        elements(root, localName).firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}
