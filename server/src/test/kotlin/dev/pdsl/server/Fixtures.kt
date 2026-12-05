package dev.pdsl.server

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

object Fixtures {
    fun png(color: Color = Color.RED, w: Int = 60, h: Int = 90): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = color
        g.fillRect(0, 0, w, h)
        g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    /** PDF with [pages] pages and an outline with chapters starting at the given pages. */
    fun pdf(file: File, pages: Int, chapters: List<Pair<String, Int>> = emptyList(), title: String? = null): File {
        PDDocument().use { doc ->
            repeat(pages) { doc.addPage(PDPage()) }
            title?.let { doc.documentInformation.title = it }
            if (chapters.isNotEmpty()) {
                val outline = PDDocumentOutline()
                chapters.forEach { (t, page) ->
                    val item = PDOutlineItem()
                    item.title = t
                    item.destination = org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination().apply {
                        this.page = doc.getPage(page - 1)
                    }
                    outline.addLast(item)
                }
                doc.documentCatalog.documentOutline = outline
            }
            doc.save(file)
        }
        return file
    }

    fun zip(file: File, entries: Map<String, ByteArray>): File {
        ZipOutputStream(file.outputStream()).use { z ->
            entries.forEach { (name, bytes) ->
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return file
    }

    fun cbz(file: File, comicInfo: String? = null): File = zip(
        file,
        buildMap {
            put("pages/10.png", png(Color.BLUE))
            put("pages/2.png", png(Color.GREEN))
            put("pages/1.png", png(Color.RED))
            put("__MACOSX/pages/._1.png", byteArrayOf(0))
            put(".hidden.png", png())
            put("notes.txt", "x".toByteArray())
            comicInfo?.let { put("ComicInfo.xml", it.toByteArray()) }
        },
    )

    fun epub(file: File): File = zip(
        file,
        linkedMapOf(
            "mimetype" to "application/epub+zip".toByteArray(),
            "META-INF/container.xml" to """<?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""".toByteArray(),
            "OEBPS/content.opf" to """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="id">urn:isbn:9788535914849</dc:identifier>
                    <dc:title>Dom Casmurro</dc:title>
                    <dc:creator>Machado de Assis</dc:creator>
                    <dc:language>pt-BR</dc:language>
                    <dc:publisher>Domínio Público</dc:publisher>
                    <dc:date>1899-01-01</dc:date>
                    <meta property="dcterms:modified">2026-01-01T00:00:00Z</meta>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="c1" href="text/cap01.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="text/cap02.xhtml" media-type="application/xhtml+xml"/>
                    <item id="cover" href="images/cover.png" media-type="image/png" properties="cover-image"/>
                  </manifest>
                  <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
                </package>""".toByteArray(),
            "OEBPS/nav.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE html>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>Sumário</title></head>
                <body><nav epub:type="toc"><ol>
                  <li><a href="text/cap01.xhtml">Do&nbsp;título</a></li>
                  <li><a href="text/cap02.xhtml#s1">Do livro</a></li>
                </ol></nav></body></html>""".toByteArray(),
            "OEBPS/text/cap01.xhtml" to "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Uma noite destas...</p></body></html>".toByteArray(),
            "OEBPS/text/cap02.xhtml" to "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p id=\"s1\">Agora que expliquei o título...</p></body></html>".toByteArray(),
            "OEBPS/images/cover.png" to png(Color.ORANGE),
        ),
    )
}
