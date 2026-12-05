@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.pdsl.reader.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Badge
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pdsl.reader.container
import dev.pdsl.reader.data.MediaTypes
import dev.pdsl.reader.data.SearchQuery
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce

/**
 * Busca com filtros e ordenação (SPEC 4.3). Só aparecem os filtros que o servidor anuncia
 * na descoberta; mudar qualquer filtro recomeça da primeira página.
 */
@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun SearchScreen(
    initialAuthor: String? = null,
    onBack: () -> Unit,
    onOpenPublication: (String) -> Unit,
    onOpenFeed: (String, String) -> Unit,
) {
    val container = LocalContext.current.container
    val session by container.sessions.session.collectAsStateWithLifecycle()
    val filters = session?.searchFilters ?: emptySet()
    val sorts = session?.searchSorts ?: emptyList()

    var text by rememberSaveable { mutableStateOf("") }
    var query by remember { mutableStateOf(SearchQuery(authors = listOfNotNull(initialAuthor))) }
    var showFilters by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }

    // Texto com espera de 400 ms para não buscar a cada letra.
    LaunchedEffect(Unit) {
        snapshotFlow { text.trim() }.debounce(400).collect { q ->
            if (q.isEmpty() || q.length >= 2) query = query.copy(q = q)
        }
    }
    val effective = query.restrictTo(filters, sorts)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        placeholder = { Text("Título, autor, série ou ISBN") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { query = query.copy(q = text.trim()) }),
                        modifier = Modifier.fillMaxWidth().padding(end = 4.dp),
                    )
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") } },
                actions = {
                    if (sorts.isNotEmpty()) Box {
                        IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Ordenar") }
                        DropdownMenu(sortMenu, onDismissRequest = { sortMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Padrão do servidor") },
                                leadingIcon = { RadioButton(selected = effective.sort == null, onClick = null) },
                                onClick = { sortMenu = false; query = query.copy(sort = null) },
                            )
                            sorts.forEach { sort ->
                                DropdownMenuItem(
                                    text = { Text(SearchQuery.SORT_LABELS[sort] ?: sort) },
                                    leadingIcon = { RadioButton(selected = effective.sort == sort, onClick = null) },
                                    onClick = { sortMenu = false; query = query.copy(sort = sort) },
                                )
                            }
                        }
                    }
                    if (filters.any { it != "q" }) {
                        IconButton(onClick = { showFilters = true }) {
                            BadgedBox(badge = { if (effective.filterCount > 0) Badge { Text("${effective.filterCount}") } }) {
                                Icon(Icons.Filled.FilterList, "Filtros")
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            ActiveFilters(effective, onChange = { query = it })
            if (!effective.isEmpty) {
                // A chave é o href: qualquer mudança de filtro recomeça da primeira página.
                FeedContent(
                    href = effective.toHref(),
                    onOpenPublication = onOpenPublication,
                    onOpenFeed = onOpenFeed,
                )
            } else {
                Text(
                    "Digite pelo menos duas letras" + if (filters.any { it != "q" }) " ou escolha um filtro." else ".",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }

    if (showFilters) {
        FiltersSheet(
            query = query,
            filters = filters,
            formats = session?.formats?.ifEmpty { null } ?: MediaTypes.supported.toList(),
            onChange = { query = it },
            onDismiss = { showFilters = false },
        )
    }
}

/** Filtros ativos em uma linha de chips removíveis. */
@Composable
private fun ActiveFilters(query: SearchQuery, onChange: (SearchQuery) -> Unit) {
    val chips = buildList<Pair<String, SearchQuery>> {
        query.authors.forEach { add("Autor: $it" to query.copy(authors = query.authors - it)) }
        query.series.forEach { add("Série: $it" to query.copy(series = query.series - it)) }
        query.seriesIds.forEach { add("Série" to query.copy(seriesIds = query.seriesIds - it)) }
        query.languages.forEach { add("Idioma: $it" to query.copy(languages = query.languages - it)) }
        query.formats.forEach { add(MediaTypes.label(it) to query.copy(formats = query.formats - it)) }
        query.identifiers.forEach { add(it to query.copy(identifiers = query.identifiers - it)) }
    }
    if (chips.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        chips.forEach { (label, without) ->
            InputChip(
                selected = true,
                onClick = { onChange(without) },
                label = { Text(label) },
                trailingIcon = { Icon(Icons.Filled.Close, "Remover filtro") },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FiltersSheet(
    query: SearchQuery,
    filters: Set<String>,
    formats: List<String>,
    onChange: (SearchQuery) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Filtros", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (query.filterCount > 0) {
                    TextButton(onClick = { onChange(SearchQuery(q = query.q, sort = query.sort)) }) { Text("Limpar") }
                }
            }
            Text("Vários valores no mesmo filtro valem como \"ou\"; filtros diferentes, como \"e\".", style = MaterialTheme.typography.bodySmall)

            if ("format" in filters) {
                SectionTitle("Formato")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    formats.forEach { f ->
                        FilterChip(
                            selected = f in query.formats,
                            onClick = { onChange(query.copy(formats = query.formats.toggle(f))) },
                            label = { Text(MediaTypes.label(f)) },
                        )
                    }
                }
            }
            if ("language" in filters) {
                SectionTitle("Idioma")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (listOf("pt", "en", "es", "ja") + query.languages).distinct().forEach { l ->
                        FilterChip(
                            selected = l in query.languages,
                            onClick = { onChange(query.copy(languages = query.languages.toggle(l))) },
                            label = { Text(LANGUAGE_LABELS[l] ?: l) },
                        )
                    }
                }
                AddValueField("Outro idioma (ex.: pt-BR, fr)") { onChange(query.copy(languages = (query.languages + it).distinct())) }
            }
            if ("author" in filters) {
                SectionTitle("Autor")
                AddValueField("Nome exato do autor") { onChange(query.copy(authors = (query.authors + it).distinct())) }
            }
            if ("series" in filters) {
                SectionTitle("Série")
                AddValueField("Nome exato da série") { onChange(query.copy(series = (query.series + it).distinct())) }
            }
            if ("identifier" in filters) {
                SectionTitle("Identificador externo")
                AddValueField("esquema:valor (ex.: isbn:9788573517893)") { v ->
                    if (':' in v) onChange(query.copy(identifiers = (query.identifiers + v).distinct()))
                }
            }
        }
    }
}

@Composable
private fun AddValueField(placeholder: String, onAdd: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    fun submit() {
        val v = value.trim()
        if (v.isNotEmpty()) onAdd(v)
        value = ""
    }
    OutlinedTextField(
        value = value,
        onValueChange = { value = it },
        placeholder = { Text(placeholder) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { submit() }),
        trailingIcon = { IconButton(onClick = ::submit) { Icon(Icons.Filled.Add, "Adicionar") } },
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun List<String>.toggle(value: String) = if (value in this) this - value else this + value

private val LANGUAGE_LABELS = mapOf("pt" to "Português", "en" to "Inglês", "es" to "Espanhol", "ja" to "Japonês")
