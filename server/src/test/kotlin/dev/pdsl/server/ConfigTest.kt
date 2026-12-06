package dev.pdsl.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConfigTest {
    @Test
    fun publicUrlWithoutSchemeGetsHttps() {
        // Caso real: "pdsl.exemplo.net" virava um `api` relativo na descoberta e o login dava 404.
        assertEquals("https://pdsl.exemplo.net", Config.normalizePublicUrl(" pdsl.exemplo.net/ "))
        assertEquals("https://livros.casa.net:8443/pdsl", Config.normalizePublicUrl("livros.casa.net:8443/pdsl"))
    }

    @Test
    fun publicUrlKeepsExplicitScheme() {
        assertEquals("http://192.168.0.10:8080", Config.normalizePublicUrl("http://192.168.0.10:8080/"))
        assertEquals("https://x.net", Config.normalizePublicUrl("https://x.net"))
        assertNull(Config.normalizePublicUrl("  "))
        assertNull(Config.normalizePublicUrl(null))
    }

    @Test
    fun invalidPublicUrlFailsAtStartup() {
        assertFailsWith<IllegalArgumentException> { Config.normalizePublicUrl("ftp://x.net") }
        assertFailsWith<IllegalArgumentException> { Config.normalizePublicUrl("https://") }
        assertFailsWith<IllegalArgumentException> { Config.normalizePublicUrl("https://x.net/?a=1") }
    }

    @Test
    fun discoveryUsesTheNormalizedUrl() {
        val config = Config.fromEnv(mapOf("PDSL_PUBLIC_URL" to "pdsl.exemplo.net"))
        assertEquals("https://pdsl.exemplo.net", config.publicUrl)
    }
}
