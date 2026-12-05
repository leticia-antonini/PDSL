package dev.pdsl.reader

import dev.pdsl.reader.reader.ComicOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class ComicOrderTest {
    @Test
    fun `ordem natural sem diferenciar maiusculas, ignorando ocultos e nao imagens`() {
        val entries = listOf(
            "Vol1/10.jpg", "Vol1/2.JPG", "Vol1/1.png", "ComicInfo.xml", "__MACOSX/Vol1/._1.png",
            ".hidden/0.jpg", "Vol1/.DS_Store", "Vol1/", "Capa.webp", "Vol1/page 3.avif",
        )
        assertEquals(
            listOf("Capa.webp", "Vol1/1.png", "Vol1/2.JPG", "Vol1/10.jpg", "Vol1/page 3.avif"),
            ComicOrder.pages(entries),
        )
    }

    @Test
    fun `numeros com zeros a esquerda`() {
        assertEquals(listOf("p1.jpg", "p02.jpg", "p3.jpg", "p010.jpg"), ComicOrder.pages(listOf("p010.jpg", "p3.jpg", "p02.jpg", "p1.jpg")))
    }
}
