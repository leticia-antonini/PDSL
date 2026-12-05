package dev.pdsl.reader

import dev.pdsl.reader.data.Locator
import dev.pdsl.reader.data.MediaTypes
import dev.pdsl.reader.data.PartInfo
import dev.pdsl.reader.data.Progress
import dev.pdsl.reader.data.PubFile
import dev.pdsl.reader.data.Publication
import dev.pdsl.reader.data.isNewer
import dev.pdsl.reader.reader.PagePosition
import dev.pdsl.reader.reader.ReadingPlan
import dev.pdsl.reader.reader.StartPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingPlanTest {
    private val pdf = PubFile("f_pdf", MediaTypes.PDF, pages = 232, sha256 = "aa", href = "/files/f_pdf")
    private val epub = PubFile("f_epub", MediaTypes.EPUB, sha256 = "bb", href = "/files/f_epub")
    private val book = Publication("p1", "Berserk", files = listOf(pdf, epub))

    private val parts = (1..3).map {
        PubFile("c$it", MediaTypes.PDF, pages = 48, href = "/files/c$it", part = PartInfo(index = it, number = it.toDouble()))
    }
    private val manga = Publication("p2", "Mangá", files = parts.reversed())

    private fun progress(fileId: String, locator: Locator, readAt: String = "2026-12-05T11:40:03.120Z", sha: String? = null) =
        Progress("p", fileId, sha, locator, readAt)

    @Test
    fun `progression da SPEC - pagina 42 de 232`() {
        val loc = ReadingPlan.pageLocator(listOf(pdf), PagePosition(0, 42), vertical = false)
        assertEquals(0.181, loc.progression, 0.0005)
        assertEquals(42, loc.page)
        assertEquals(232, loc.pages)
    }

    @Test
    fun `progression conta todas as partes`() {
        val seq = ReadingPlan.sequenceOf(manga, parts[1])
        assertEquals(listOf("c1", "c2", "c3"), seq.map { it.id })
        val loc = ReadingPlan.pageLocator(seq, PagePosition(1, 24), vertical = false)
        assertEquals((48 + 24) / 144.0, loc.progression, 0.0001)
        val back = ReadingPlan.positionFor(seq, loc.progression, vertical = false)
        assertEquals(PagePosition(1, 24), back)
    }

    @Test
    fun `webtoon guarda a fracao da pagina`() {
        val loc = ReadingPlan.pageLocator(listOf(pdf), PagePosition(0, 10, 0.5), vertical = true)
        assertEquals(0.5, loc.pageProgression!!, 0.0001)
        val back = ReadingPlan.positionFor(listOf(pdf), loc.progression, vertical = true)
        assertEquals(10, back.page)
        assertEquals(0.5, back.pageProgression, 0.05) // progression tem 4 casas decimais
    }

    @Test
    fun `mesmo arquivo usa localizador exato`() {
        val saved = progress("f_pdf", Locator("page", 0.181, page = 42, pages = 232), sha = "aa")
        val plan = ReadingPlan.plan(book, null, saved) { true }!!
        assertEquals("f_pdf", plan.file.id)
        assertTrue(plan.start is StartPosition.Exact)
    }

    @Test
    fun `arquivo substituido com menos paginas cai para progression`() {
        val saved = progress("f_pdf", Locator("page", 0.9, page = 300, pages = 320), sha = "old")
        val plan = ReadingPlan.plan(book, null, saved) { true }!!
        assertEquals(StartPosition.Approximate(0.9), plan.start)
    }

    @Test
    fun `outro formato usa so progression`() {
        val saved = progress("f_epub", Locator("epub", 0.37, href = "OEBPS/c7.xhtml", chapterProgression = 0.4))
        val plan = ReadingPlan.plan(book, "f_pdf", saved) { true }!!
        assertEquals(StartPosition.Approximate(0.37), plan.start)
        val pos = ReadingPlan.resolveStart(listOf(pdf), 0, plan.start, vertical = false)
        assertEquals(86, pos.page) // ceil(0.37 * 232)
    }

    @Test
    fun `continuar abre a parte salva`() {
        val saved = progress("c3", Locator("page", 0.9, page = 30, pages = 48))
        val plan = ReadingPlan.plan(manga, null, saved) { true }!!
        assertEquals("c3", plan.file.id)
        assertEquals(StartPosition.Exact(saved.locator), plan.start)
    }

    @Test
    fun `parte escolhida pelo usuario comeca do inicio`() {
        val saved = progress("c3", Locator("page", 0.9, page = 30, pages = 48))
        val plan = ReadingPlan.plan(manga, "c1", saved) { true }!!
        assertEquals("c1", plan.file.id)
        assertEquals(StartPosition.Beginning, plan.start)
    }

    @Test
    fun `sem nada baixado nao ha plano`() {
        assertEquals(null, ReadingPlan.plan(book, null, null) { false })
    }

    @Test
    fun `mais recente vence pelo readAt`() {
        val a = progress("x", Locator("page", 0.1, page = 1, pages = 2), readAt = "2026-12-05T11:40:03.120Z")
        val b = a.copy(readAt = "2026-12-05T11:40:03.121Z")
        assertTrue(isNewer(b, a))
        assertFalse(isNewer(a, b))
        assertFalse(isNewer(a, a))
    }
}
