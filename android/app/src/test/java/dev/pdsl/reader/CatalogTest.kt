package dev.pdsl.reader

import dev.pdsl.reader.data.CatalogAlert
import dev.pdsl.reader.data.CatalogAlerts
import dev.pdsl.reader.data.CatalogChange
import dev.pdsl.reader.data.ExternalIds
import dev.pdsl.reader.data.Identifier
import dev.pdsl.reader.data.NewPart
import dev.pdsl.reader.data.NotificationPrefs
import dev.pdsl.reader.data.PartInfo
import dev.pdsl.reader.data.Publication
import dev.pdsl.reader.data.SearchQuery
import dev.pdsl.reader.data.SeriesInfo
import dev.pdsl.reader.data.SeriesOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogTest {

    // ------------------------------------------------------------ Busca (SPEC 4.3)

    @Test fun searchHrefRepeatsFiltersAndEncodes() {
        val q = SearchQuery(
            q = "berserk vol",
            formats = listOf("application/pdf", "application/vnd.comicbook+zip"),
            languages = listOf("pt"),
            identifiers = listOf("isbn:9788573517893"),
            sort = "series",
        )
        assertEquals(
            "/catalog/search?q=berserk%20vol&language=pt&format=application%2Fpdf&format=application%2Fvnd.comicbook%2Bzip" +
                "&identifier=isbn%3A9788573517893&sort=series",
            q.toHref(),
        )
        assertEquals("/catalog/search", SearchQuery().toHref())
    }

    @Test fun searchDropsFiltersTheServerDoesNotAnnounce() {
        val q = SearchQuery(q = "x", authors = listOf("A"), formats = listOf("application/pdf"), sort = "published")
        val r = q.restrictTo(setOf("q", "format"), listOf("title", "added"))
        assertEquals(emptyList<String>(), r.authors)
        assertEquals(listOf("application/pdf"), r.formats)
        assertNull(r.sort)
        assertEquals(1, r.filterCount)
    }

    // ------------------------------------------------------------ Identificadores (SPEC 4.10)

    @Test fun identifierLinks() {
        assertEquals("https://anilist.co/manga/30002", ExternalIds.url(Identifier("anilist", "30002")))
        assertEquals("https://openlibrary.org/books/OL24275237M", ExternalIds.url(Identifier("openlibrary", "OL24275237M")))
        assertEquals("https://openlibrary.org/works/OL45883W", ExternalIds.url(Identifier("openlibrary", "OL45883W")))
        assertEquals("https://doi.org/10.1000%2Fxyz123", ExternalIds.url(Identifier("doi", "10.1000/xyz123")))
        assertNull(ExternalIds.url(Identifier("isbn", "9788573517893")))
        // Esquemas privados ou desconhecidos são ignorados.
        assertEquals(1, ExternalIds.known(listOf(Identifier("x-calibre", "12"), Identifier("isbn", "978"))).size)
    }

    // ------------------------------------------------------------ Séries (SPEC 4.9)

    @Test fun seriesHrefIsRecognized() {
        assertEquals("ser_Bz9", SeriesOrder.seriesIdFromHref("/series/ser_Bz9/publications"))
        assertEquals("ser_Bz9", SeriesOrder.seriesIdFromHref("/api/v0/series/ser_Bz9/publications?cursor=a"))
        assertNull(SeriesOrder.seriesIdFromHref("/catalog/series"))
    }

    @Test fun nextVolumeIsTheSmallestLargerPosition() {
        val v1 = pub("p1", "s", 1.0)
        val v2 = pub("p2", "s", 2.0)
        val v2b = pub("p2b", "s", 2.5)
        val v4 = pub("p4", "s", 4.0)
        val noPos = pub("px", "s", null)
        assertEquals("p2", SeriesOrder.nextVolume(v1, listOf(v4, v2b, v2, noPos, v1))?.id)
        assertEquals("p4", SeriesOrder.nextVolume(v2b, listOf(v4, v2b, v2, v1))?.id)
        assertNull(SeriesOrder.nextVolume(v4, listOf(v4, v2, v1)))
        assertNull(SeriesOrder.nextVolume(noPos, listOf(v4)))
    }

    // ------------------------------------------------------------ Notificações (SPEC 8.7)

    @Test fun newPartsOfStartedPublicationBecomeOneNotification() {
        val berserk = pub("pub_b", "ser_b", 1.0, title = "Berserk")
        val changes = listOf(
            updated("c1", berserk, part(4), part(5)),
            updated("c2", berserk, part(6), part(7)),
            updated("c3", pub("pub_other", null, null), part(1)), // não começada: sem aviso
        )
        val alerts = CatalogAlerts.build(changes, started = setOf("pub_b"), readSeries = emptySet(), NotificationPrefs(), "Casa")
        assertEquals(1, alerts.size)
        assertEquals(CatalogAlert.Kind.NewParts, alerts[0].kind)
        assertEquals("Berserk", alerts[0].title)
        assertEquals("Capítulos 4 a 7 disponíveis", alerts[0].text)
        assertEquals("pub_b", alerts[0].publicationId)
    }

    @Test fun partsTextVariants() {
        assertEquals("Capítulo 4: O Guardião disponível", CatalogAlerts.partsText(listOf(part(4, "O Guardião"))))
        assertEquals("Capítulos 4, 6 e 9 disponíveis", CatalogAlerts.partsText(listOf(part(4), part(6), part(9))))
        assertEquals("2 capítulos novos disponíveis", CatalogAlerts.partsText(listOf(NewPart("a"), NewPart("b"))))
    }

    @Test fun newVolumeOfReadSeriesAndOtherAdditions() {
        val v42 = pub("pub_42", "ser_b", 42.0, title = "Berserk 42", seriesName = "Berserk")
        val other = pub("pub_new", null, null, title = "Dom Casmurro")
        val changes = listOf(added("c1", v42), added("c2", other))
        val defaults = CatalogAlerts.build(changes, emptySet(), setOf("ser_b"), NotificationPrefs(), "Casa")
        assertEquals(1, defaults.size)
        assertEquals("Novo volume de Berserk", defaults[0].title)
        assertEquals("Volume 42: Berserk 42", defaults[0].text)

        val all = CatalogAlerts.build(changes, emptySet(), setOf("ser_b"), NotificationPrefs(otherAdditions = true), "Casa")
        assertEquals(2, all.size)
        assertEquals("Novo livro em Casa", all[1].title)
        assertEquals("Dom Casmurro", all[1].text)
    }

    @Test fun metadataUpdatesAndRemovalsDoNotNotify() {
        val p = pub("pub_b", "ser_b", 1.0)
        val changes = listOf(
            CatalogChange(id = "c1", type = CatalogChange.UPDATED, publication = p, fields = listOf("metadata", "cover")),
            CatalogChange(id = "c2", type = CatalogChange.REMOVED, publicationId = "pub_b"),
        )
        val alerts = CatalogAlerts.build(changes, setOf("pub_b"), setOf("ser_b"), NotificationPrefs(otherAdditions = true), null)
        assertTrue(alerts.isEmpty())
    }

    @Test fun switchedOffTypesAreSilent() {
        val p = pub("pub_b", "ser_b", 1.0)
        val off = NotificationPrefs(newParts = false, newVolumes = false, otherAdditions = false)
        assertTrue(CatalogAlerts.build(listOf(updated("c", p, part(2))), setOf("pub_b"), emptySet(), off, null).isEmpty())
    }

    companion object {
        fun pub(id: String, seriesId: String?, position: Double?, title: String = id, seriesName: String = "Série") = Publication(
            id = id,
            title = title,
            series = if (seriesId != null || position != null) SeriesInfo(seriesId, seriesName, position) else null,
        )

        fun part(n: Int, title: String? = null) = NewPart("file_$n", "application/pdf", PartInfo(index = n, number = n.toDouble(), title = title))

        fun updated(id: String, p: Publication, vararg parts: NewPart) =
            CatalogChange(id = id, type = CatalogChange.UPDATED, publication = p, fields = listOf("files"), newParts = parts.toList())

        fun added(id: String, p: Publication) = CatalogChange(id = id, type = CatalogChange.ADDED, publication = p)
    }
}
