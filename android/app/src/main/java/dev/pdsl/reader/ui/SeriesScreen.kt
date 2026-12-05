@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.pdsl.reader.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pdsl.reader.container
import dev.pdsl.reader.data.ExternalIds
import dev.pdsl.reader.data.Identifier
import dev.pdsl.reader.data.Publication
import dev.pdsl.reader.data.Series
import dev.pdsl.reader.data.SeriesOrder

/** Tela de uma série (SPEC 4.9): dados da série e os volumes em ordem. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeriesScreen(seriesId: String, title: String, onBack: () -> Unit, onOpenPublication: (String) -> Unit) {
    val container = LocalContext.current.container
    var series by remember { mutableStateOf<Series?>(null) }
    LaunchedEffect(seriesId) {
        if (container.sessions.current?.hasSeries == true) {
            series = runCatching { container.api.series(seriesId) }.getOrNull()
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(series?.name ?: title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") } },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            FeedContent(
                href = "/series/${java.net.URLEncoder.encode(seriesId, "UTF-8")}/publications",
                onOpenPublication = onOpenPublication,
                onOpenFeed = { _, _ -> },
                header = { series?.let { SeriesHeader(it) } },
            )
        }
    }
}

@Composable
private fun SeriesHeader(series: Series) {
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // A capa da série usa o mesmo componente das publicações.
            CoverImage(Publication(id = series.id, title = series.name, cover = series.cover), Modifier.width(96.dp), thumbnail = false)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(series.name, style = MaterialTheme.typography.titleLarge)
                if (series.authors.isNotEmpty()) Text(series.authors.joinToString { it.name }, style = MaterialTheme.typography.bodyMedium)
                val facts = listOfNotNull(
                    SeriesOrder.statusLabel(series.status),
                    volumesLabel(series.publicationCount, series.totalVolumes),
                    series.language,
                )
                if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            }
        }
        series.description?.let { description ->
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable { expanded = !expanded },
            )
        }
        IdentifierChips(series.identifiers)
    }
}

private fun volumesLabel(count: Int?, total: Int?): String? = when {
    count != null && total != null -> "$count de $total volumes no servidor"
    count != null -> if (count == 1) "1 volume" else "$count volumes"
    total != null -> "$total volumes"
    else -> null
}

/**
 * Identificadores externos (SPEC 4.10). Esquemas com página abrem o navegador; os outros
 * (ISBN, ISSN) copiam o valor. Esquemas desconhecidos ficam de fora.
 */
@Composable
fun IdentifierChips(identifiers: List<Identifier>) {
    val known = ExternalIds.known(identifiers)
    if (known.isEmpty()) return
    val context = LocalContext.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        known.forEach { id ->
            val url = ExternalIds.url(id)
            AssistChip(
                onClick = {
                    if (url != null) {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    } else {
                        context.getSystemService(android.content.ClipboardManager::class.java)
                            .setPrimaryClip(android.content.ClipData.newPlainText(ExternalIds.label(id), id.value))
                        android.widget.Toast.makeText(context, "${ExternalIds.label(id)} copiado", android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                label = { Text(if (url != null) ExternalIds.label(id) else "${ExternalIds.label(id)} ${id.value}") },
                trailingIcon = if (url != null) {
                    { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.padding(start = 2.dp).width(AssistChipDefaults.IconSize)) }
                } else null,
            )
        }
    }
}
