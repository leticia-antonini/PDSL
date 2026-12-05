package dev.pdsl.reader.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BorderColor
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.automirrored.filled.StickyNote2
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pdsl.reader.data.Annotation
import kotlin.math.roundToInt

/** Cores da SPEC 7.2. Cores desconhecidas aparecem como amarelo. */
fun annotationColor(name: String?): Color = when (name) {
    "green" -> Color(0xFF8BD17C)
    "blue" -> Color(0xFF7CB8F0)
    "pink" -> Color(0xFFF59AC0)
    "purple" -> Color(0xFFB79CF0)
    "orange" -> Color(0xFFF7B267)
    else -> Color(0xFFFFE066)
}

private val COLOR_NAMES = mapOf(
    "yellow" to "Amarelo", "green" to "Verde", "blue" to "Azul",
    "pink" to "Rosa", "purple" to "Roxo", "orange" to "Laranja",
)

/** O que o editor está editando: uma anotação existente ou uma nova, ainda não gravada. */
data class AnnotationDraft(
    val kind: String,
    val color: String? = "yellow",
    val note: String? = null,
    /** Trecho ou descrição mostrado no topo do editor. */
    val excerpt: String? = null,
    val existingId: String? = null,
)

/** Editor de cor e nota, compartilhado pelos dois leitores. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnnotationEditorSheet(
    draft: AnnotationDraft,
    noteLimit: Int,
    onSave: (color: String?, note: String?) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var color by remember { mutableStateOf(draft.color ?: "yellow") }
    var note by remember { mutableStateOf(draft.note.orEmpty()) }
    val noteRequired = draft.kind == Annotation.NOTE
    val title = when (draft.kind) {
        Annotation.BOOKMARK -> "Marcador"
        Annotation.NOTE -> "Nota"
        else -> "Destaque"
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (onDelete != null) IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "Apagar") }
            }
            draft.excerpt?.let {
                Text(
                    "“$it”",
                    style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (draft.kind == Annotation.HIGHLIGHT) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Annotation.COLORS.forEach { c ->
                        Box(
                            Modifier
                                .size(36.dp)
                                .background(annotationColor(c), CircleShape)
                                .border(if (c == color) 3.dp else 1.dp, if (c == color) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.2f), CircleShape)
                                .clickable { color = c },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (c == color) Icon(Icons.Filled.Check, COLOR_NAMES[c], tint = Color.Black.copy(alpha = 0.7f))
                        }
                    }
                }
            }
            OutlinedTextField(
                value = note,
                onValueChange = { if (it.length <= noteLimit) note = it },
                label = {
                    Text(
                        when (draft.kind) {
                            Annotation.BOOKMARK -> "Nome do marcador (opcional)"
                            Annotation.NOTE -> "Nota"
                            else -> "Nota (opcional)"
                        },
                    )
                },
                minLines = if (draft.kind == Annotation.BOOKMARK) 1 else 3,
                modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("Cancelar") }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { onSave(color.takeIf { draft.kind == Annotation.HIGHLIGHT }, note.trim().ifEmpty { null }) },
                    enabled = !noteRequired || note.isNotBlank(),
                ) { Text("Salvar") }
            }
        }
    }
}

/** Lista de marcadores, destaques e notas do livro (SPEC 7.5: em ordem de leitura). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnnotationsListSheet(
    annotations: List<Annotation>,
    currentFileId: String,
    describe: (Annotation) -> String,
    onOpen: (Annotation) -> Unit,
    onEdit: (Annotation) -> Unit,
    onDismiss: () -> Unit,
) {
    var filter by remember { mutableStateOf<String?>(null) }
    val shown = annotations.filter { filter == null || it.kind == filter }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth()) {
            Text("Marcadores e anotações", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 20.dp))
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(null to "Todos", Annotation.BOOKMARK to "Marcadores", Annotation.HIGHLIGHT to "Destaques", Annotation.NOTE to "Notas")
                    .forEach { (kind, label) ->
                        val count = annotations.count { kind == null || it.kind == kind }
                        FilterChip(selected = filter == kind, onClick = { filter = kind }, label = { Text("$label ($count)") })
                    }
            }
            LazyColumn(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                if (shown.isEmpty()) {
                    item {
                        Text(
                            "Nada ainda. Toque no marcador da barra superior para marcar a página, ou selecione um trecho para destacar.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(20.dp),
                        )
                    }
                }
                items(shown, key = { it.id }) { a ->
                    val otherFile = a.fileId != null && a.fileId != currentFileId
                    ListItem(
                        leadingContent = {
                            Icon(
                                when (a.kind) {
                                    Annotation.BOOKMARK -> Icons.Filled.Bookmark
                                    Annotation.NOTE -> Icons.AutoMirrored.Filled.StickyNote2
                                    else -> Icons.Filled.BorderColor
                                },
                                null,
                                tint = if (a.kind == Annotation.HIGHLIGHT) annotationColor(a.color) else MaterialTheme.colorScheme.primary,
                            )
                        },
                        overlineContent = {
                            val where = describe(a) + if (otherFile) " · posição aproximada" else ""
                            Text(where)
                        },
                        headlineContent = {
                            val excerpt = a.locator?.text?.highlight
                            Text(
                                when {
                                    excerpt != null -> "“$excerpt”"
                                    a.kind == Annotation.BOOKMARK -> a.note ?: "Marcador"
                                    a.kind == Annotation.NOTE -> a.note.orEmpty()
                                    else -> "Destaque na página ${a.locator?.page ?: "?"}"
                                },
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        supportingContent = if (a.note != null && a.kind == Annotation.HIGHLIGHT) {
                            { Text(a.note, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                        } else null,
                        trailingContent = {
                            IconButton(onClick = { onEdit(a) }) { Icon(Icons.Filled.BorderColor, "Editar") }
                        },
                        modifier = Modifier.clickable { onOpen(a) },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

fun percentLabel(progression: Double?): String = "${((progression ?: 0.0) * 100).roundToInt()}%"
