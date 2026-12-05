@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.pdsl.reader.reader.epub

import android.content.Context
import kotlinx.serialization.json.Json
import org.readium.r2.navigator.epub.EpubPreferences

/**
 * Guarda no aparelho as preferências do leitor EPUB (tema, tamanho da letra, rolagem…),
 * para que valham em todos os livros e sobrevivam ao fechar o app.
 */
class EpubPreferencesStore(context: Context) {
    private val prefs = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun load(): EpubPreferences = prefs.getString(KEY, null)
        ?.let { runCatching { json.decodeFromString(EpubPreferences.serializer(), it) }.getOrNull() }
        ?: EpubPreferences()

    fun save(preferences: EpubPreferences) {
        prefs.edit().putString(KEY, json.encodeToString(EpubPreferences.serializer(), preferences)).apply()
    }

    private companion object {
        const val KEY = "epubPreferences"
    }
}
