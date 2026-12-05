package dev.pdsl.server

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MediaTest {
    private val dir = Files.createTempDirectory("pdsl-media").toFile()

    @Test
    fun naturalOrder() {
        val sorted = listOf("10.jpg", "2.jpg", "1.jpg", "B/1.jpg", "a/2.jpg", "a/10.jpg").sortedWith(NaturalOrder)
        assertEquals(listOf("1.jpg", "2.jpg", "10.jpg", "a/2.jpg", "a/10.jpg", "B/1.jpg"), sorted)
    }

    @Test
    fun cbzCountsOnlyVisibleImages() {
        val info = Media.analyze(Fixtures.cbz(dir.resolve("a.cbz")), MediaTypes.CBZ)
        assertEquals(3, info.pages)
        assertNotNull(Media.coverImage(dir.resolve("a.cbz"), MediaTypes.CBZ))
    }

    @Test
    fun cbzComicInfoMangaDirection() {
        val xml = "<ComicInfo><Title>Cap 1</Title><Series>Berserk</Series><Number>1</Number><Writer>Kentaro Miura</Writer><Manga>YesAndRightToLeft</Manga></ComicInfo>"
        val info = Media.analyze(Fixtures.cbz(dir.resolve("b.cbz"), xml), MediaTypes.CBZ)
        assertEquals("rtl", info.meta.readingDirection)
        assertEquals("Berserk", info.meta.seriesName)
        assertEquals("Kentaro Miura", info.meta.authors.single().name)
    }

    @Test
    fun pdfPagesAndChaptersFromOutline() {
        val f = Fixtures.pdf(dir.resolve("m.pdf"), 10, listOf("O Espadachim Negro" to 1, "A Marca" to 5), title = "Berserk 1")
        val info = Media.analyze(f, MediaTypes.PDF)
        assertEquals(10, info.pages)
        assertEquals(listOf(1, 5), info.chapters!!.map { it.page })
        assertEquals("A Marca", info.chapters!![1].title)
        assertEquals("Berserk 1", info.meta.title)
        assertNotNull(Media.coverImage(f, MediaTypes.PDF))
    }

    @Test
    fun epubMetadataChaptersAndCover() {
        val f = Fixtures.epub(dir.resolve("d.epub"))
        val info = Media.analyze(f, MediaTypes.EPUB)
        assertEquals("Dom Casmurro", info.meta.title)
        assertEquals("Machado de Assis", info.meta.authors.single().name)
        assertEquals(listOf("OEBPS/text/cap01.xhtml", "OEBPS/text/cap02.xhtml"), info.chapters!!.map { it.href })
        assertEquals("Do título", info.chapters!![0].title)
        assertTrue(info.meta.identifiers.any { it.scheme == "isbn" && it.value == "9788535914849" })
        assertNotNull(Media.coverImage(f, MediaTypes.EPUB))
    }
}
