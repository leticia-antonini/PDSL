package dev.pdsl.reader

import dev.pdsl.reader.data.Feed
import dev.pdsl.reader.data.ReadingDirection
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JsonTest {
    // Mesma configuração do AppContainer.
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = false
        isLenient = true
    }

    @Test
    fun `aceita nulls explicitos e campos desconhecidos`() {
        val feed = json.decodeFromString(
            Feed.serializer(),
            """{"id":"root","title":"Biblioteca","navigation":null,"page":{"size":50,"next":null},"extra":1,
               "publications":[{"id":"p","title":"T","authors":null,"cover":null,"readingDirection":"xyz",
               "files":[{"id":"f","mediaType":"application/epub+zip","href":"/files/f","pages":null,"chapters":null,"part":null}]}]}""",
        )
        assertNull(feed.page?.next)
        assertEquals(0, feed.navigation.size)
        val pub = feed.publications.single()
        assertEquals(ReadingDirection.LTR, pub.readingDirection)
        assertNull(pub.cover)
        assertNull(pub.files.single().pages)
    }
}
