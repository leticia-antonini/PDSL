package dev.pdsl.reader

import dev.pdsl.reader.data.EventsClient
import dev.pdsl.reader.data.PdslApi
import org.junit.Assert.assertEquals
import org.junit.Test

class UrlsTest {
    private val api = "https://livros.casa.net/api/v0"

    @Test
    fun `hrefs relativos a api`() {
        assertEquals("$api/catalog/recent", PdslApi.resolveHref(api, "/catalog/recent"))
        assertEquals("$api/catalog/recent?cursor=x", PdslApi.resolveHref(api, "/catalog/recent?cursor=x"))
        assertEquals("$api/files/f1", PdslApi.resolveHref("$api/", "files/f1"))
        assertEquals("$api/catalog", PdslApi.resolveHref(api, "/api/v0/catalog"))
        assertEquals("https://cdn.x/y.jpg", PdslApi.resolveHref(api, "https://cdn.x/y.jpg"))
    }

    @Test
    fun `api da descoberta`() {
        assertEquals("http://192.168.0.10:8080/api/v0", PdslApi.resolveApiUrl("http://192.168.0.10:8080", "/api/v0"))
        assertEquals("http://192.168.0.10:8080/api/v0", PdslApi.resolveApiUrl("http://192.168.0.10:8080", "http://localhost:8080/api/v0"))
        assertEquals(api, PdslApi.resolveApiUrl("https://livros.casa.net", "$api/"))
        // PDSL_PUBLIC_URL sem esquema: herda o esquema digitado em vez de virar caminho relativo.
        assertEquals(api, PdslApi.resolveApiUrl("https://livros.casa.net", "livros.casa.net/api/v0"))
        assertEquals("http://192.168.0.10:8080/api/v0", PdslApi.resolveApiUrl("http://192.168.0.10:8080", "192.168.0.10:8080/api/v0"))
        assertEquals(api, PdslApi.resolveApiUrl("https://livros.casa.net", "//livros.casa.net/api/v0"))
        assertEquals("https://livros.casa.net/api/v0", PdslApi.resolveApiUrl("https://livros.casa.net", "api/v0"))
        assertEquals("https://livros.casa.net", PdslApi.normalizeServerUrl(" livros.casa.net/ "))
    }

    @Test
    fun `url do websocket`() {
        assertEquals("wss://livros.casa.net/api/v0/events", EventsClient.eventsUrl(api))
        assertEquals("ws://192.168.0.10:8080/api/v0/events", EventsClient.eventsUrl("http://192.168.0.10:8080/api/v0"))
    }
}
