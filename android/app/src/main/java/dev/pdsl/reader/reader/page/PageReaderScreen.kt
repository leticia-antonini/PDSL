package dev.pdsl.reader.reader.page

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.BorderColor
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FormatListBulleted
import androidx.compose.material.icons.filled.ViewDay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.pdsl.reader.container
import dev.pdsl.reader.data.Annotation
import dev.pdsl.reader.data.DownloadState
import dev.pdsl.reader.data.Rect as PageRect
import dev.pdsl.reader.reader.AnnotationDraft
import dev.pdsl.reader.reader.AnnotationEditorSheet
import dev.pdsl.reader.reader.AnnotationsListSheet
import dev.pdsl.reader.reader.percentLabel
import dev.pdsl.reader.data.Progress
import dev.pdsl.reader.data.PubFile
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun PageReaderScreen(publicationId: String, fileId: String?, onBack: () -> Unit, onOpenPublication: (String) -> Unit) {
    val context = LocalContext.current
    val vm: PageReaderViewModel = viewModel(key = "page:$publicationId:$fileId") {
        PageReaderViewModel(context.container, publicationId, fileId)
    }
    val state by vm.state.collectAsStateWithLifecycle()

    // Envia a posição ao ir para segundo plano (SPEC 6.4).
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.flush() }
    ImmersiveMode()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when (val s = state) {
            PageReaderState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            is PageReaderState.Error -> Column(
                Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(s.message, color = Color.White)
                Spacer(Modifier.size(16.dp))
                Button(onClick = onBack) { Text("Voltar") }
            }
            is PageReaderState.Ready -> ReaderContent(vm, s, onBack, onOpenPublication)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderContent(vm: PageReaderViewModel, ready: PageReaderState.Ready, onBack: () -> Unit, onOpenPublication: (String) -> Unit) {
    var chromeVisible by remember { mutableStateOf(true) }
    var showContents by remember { mutableStateOf(false) }
    var showAnnotations by remember { mutableStateOf(false) }
    /** Modo destaque: arrastar sobre a página desenha uma região (SPEC 7.2, `rects`). */
    var drawMode by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<PageEditing?>(null) }
    val position by vm.position.collectAsState()
    val pendingRemote by vm.pendingRemote.collectAsState()
    val annotations by vm.annotations.collectAsState()
    val nextVolume by vm.nextVolume.collectAsState()
    val toggleChrome = { chromeVisible = !chromeVisible }
    val marks = PageMarks(
        annotations = annotations,
        drawMode = drawMode,
        onHighlightTap = { a -> editing = PageEditing.Existing(a) },
        onDrawn = { page, rect -> editing = PageEditing.NewHighlight(page, rect) },
    )

    androidx.compose.runtime.key(ready.generation) {
        if (ready.mode == ReaderMode.VERTICAL) {
            WebtoonView(vm, ready, onTap = toggleChrome, marks = marks)
        } else {
            PagedView(vm, ready, onTapCenter = toggleChrome, marks = marks)
        }
    }

    val atEnd = position.page >= ready.source.pageCount
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()) {
            AnimatedVisibility(chromeVisible, enter = fadeIn(), exit = fadeOut()) {
                ReaderTopBar(
                    vm, ready, onBack,
                    onContents = { showContents = true },
                    bookmarked = vm.bookmarkOn(annotations, ready, position.page) != null,
                    drawMode = drawMode,
                    onToggleDraw = { drawMode = !drawMode },
                    onAnnotations = { showAnnotations = true },
                )
            }
            if (drawMode) DrawModeBanner(onDone = { drawMode = false })
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            if (atEnd && ready.hasNextPart) NextPartCard(vm, ready)
            val next = nextVolume
            if (atEnd && !ready.hasNextPart && next != null) NextVolumeCard(next.title, onOpen = { onOpenPublication(next.id) })
            AnimatedVisibility(chromeVisible, enter = fadeIn(), exit = fadeOut()) {
                ReaderBottomBar(vm, ready, position.page, onAddNote = if (vm.annotationsEnabled) {
                    { editing = PageEditing.NewNote(position.page) }
                } else null)
            }
        }
    }

    if (showContents) ContentsSheet(vm, ready, position.page, onDismiss = { showContents = false })
    if (showAnnotations) {
        AnnotationsListSheet(
            annotations = annotations,
            currentFileId = ready.file.id,
            describe = { a -> describePage(ready, a) },
            onOpen = { a -> showAnnotations = false; vm.goTo(a) },
            onEdit = { a -> showAnnotations = false; editing = PageEditing.Existing(a) },
            onDismiss = { showAnnotations = false },
        )
    }
    editing?.let { e ->
        val draft = when (e) {
            is PageEditing.Existing -> AnnotationDraft(e.annotation.kind, e.annotation.color ?: "yellow", e.annotation.note, e.annotation.locator?.text?.highlight, e.annotation.id)
            is PageEditing.NewHighlight -> AnnotationDraft(Annotation.HIGHLIGHT, "yellow", excerpt = "Região na página ${e.page}")
            is PageEditing.NewNote -> AnnotationDraft(Annotation.NOTE, null, excerpt = "Página ${e.page}")
        }
        AnnotationEditorSheet(
            draft = draft,
            noteLimit = vm.noteLimit,
            onSave = { color, note ->
                editing = null
                when (e) {
                    is PageEditing.Existing -> vm.editAnnotation(e.annotation.id, color, note)
                    is PageEditing.NewHighlight -> vm.addHighlight(e.page, listOf(e.rect), color, note)
                    is PageEditing.NewNote -> note?.let { vm.addNote(e.page, it) }
                }
            },
            onDelete = (e as? PageEditing.Existing)?.let { ex -> { editing = null; vm.deleteAnnotation(ex.annotation.id) } },
            onDismiss = { editing = null },
        )
    }
    pendingRemote?.let { RemotePositionDialog(it, ready, vm) }
}

/** O que está aberto no editor de anotações. */
private sealed interface PageEditing {
    data class Existing(val annotation: Annotation) : PageEditing
    data class NewHighlight(val page: Int, val rect: PageRect) : PageEditing
    data class NewNote(val page: Int) : PageEditing
}

/** Anotações e callbacks repassados às páginas. */
private class PageMarks(
    val annotations: List<Annotation>,
    val drawMode: Boolean,
    val onHighlightTap: (Annotation) -> Unit,
    val onDrawn: (page: Int, rect: PageRect) -> Unit,
)

private fun describePage(ready: PageReaderState.Ready, a: Annotation): String {
    val file = ready.sequence.firstOrNull { it.id == a.fileId }
    val page = a.locator?.page
    return listOfNotNull(
        file?.let { partLabel(it) },
        page?.let { "Página $it" } ?: percentLabel(a.locator?.progression),
    ).joinToString(" · ")
}

@Composable
private fun DrawModeBanner(onDone: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Arraste sobre a página para destacar uma região.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onDone) { Text("Concluir") }
        }
    }
}

@Composable
private fun NextVolumeCard(title: String, onOpen: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(12.dp),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Próximo volume", style = MaterialTheme.typography.titleSmall)
                Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.size(12.dp))
            Button(onClick = onOpen) { Text("Abrir") }
        }
    }
}

// ---------------------------------------------------------------- Modo paginado (LTR e mangá RTL)

@Composable
private fun PagedView(vm: PageReaderViewModel, ready: PageReaderState.Ready, onTapCenter: () -> Unit, marks: PageMarks) {
    val rtl = ready.mode == ReaderMode.RTL
    val pagerState = rememberPagerState(initialPage = ready.start.page - 1) { ready.source.pageCount }
    var zoomed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.distinctUntilChanged().collect { vm.onPageVisible(it + 1) }
    }
    LaunchedEffect(pagerState) {
        vm.jumps.collect { pagerState.scrollToPage(it.page - 1) }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val targetWidth = (constraints.maxWidth * 1.5f).roundToInt()
        // reverseLayout: no mangá a próxima página fica à esquerda.
        HorizontalPager(
            state = pagerState,
            reverseLayout = rtl,
            beyondViewportPageCount = 1,
            userScrollEnabled = !zoomed && !marks.drawMode,
            key = { it },
            modifier = Modifier.fillMaxSize(),
        ) { index ->
            ZoomablePage(
                vm = vm,
                index = index,
                pageSize = ready.sizes[index],
                highlights = vm.highlightsOn(marks.annotations, ready, index + 1),
                drawMode = marks.drawMode,
                onHighlightTap = marks.onHighlightTap,
                onDrawn = { marks.onDrawn(index + 1, it) },
                targetWidth = targetWidth,
                onZoomChanged = { zoomed = it },
                onTap = { offset, size ->
                    val third = size.width / 3f
                    val step = when {
                        offset.x < third -> if (rtl) 1 else -1
                        offset.x > size.width - third -> if (rtl) -1 else 1
                        else -> 0
                    }
                    if (step == 0) onTapCenter()
                    else scope.launch {
                        val target = (pagerState.currentPage + step).coerceIn(0, ready.source.pageCount - 1)
                        pagerState.animateScrollToPage(target)
                    }
                },
            )
        }
    }
}

@Composable
private fun ZoomablePage(
    vm: PageReaderViewModel,
    index: Int,
    pageSize: android.util.Size,
    highlights: List<Annotation>,
    drawMode: Boolean,
    onHighlightTap: (Annotation) -> Unit,
    onDrawn: (PageRect) -> Unit,
    targetWidth: Int,
    onZoomChanged: (Boolean) -> Unit,
    onTap: (Offset, IntSize) -> Unit,
) {
    val bitmap = rememberPageBitmap(vm, index, targetWidth)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragEnd by remember { mutableStateOf<Offset?>(null) }
    val transform = rememberTransformableState { zoomChange, panChange, _ ->
        scale = (scale * zoomChange).coerceIn(1f, 5f)
        val maxX = size.width * (scale - 1) / 2
        val maxY = size.height * (scale - 1) / 2
        offset = if (scale <= 1f) Offset.Zero else Offset(
            (offset.x + panChange.x).coerceIn(-maxX, maxX),
            (offset.y + panChange.y).coerceIn(-maxY, maxY),
        )
    }
    LaunchedEffect(scale > 1f) { onZoomChanged(scale > 1f) }
    val image = PageGeometry.fittedRect(size, pageSize)
    // Os gestos ficam ativos entre recomposições: leem sempre os valores atuais.
    val currentImage by rememberUpdatedState(image)
    val currentHighlights by rememberUpdatedState(highlights)
    val currentOnDrawn by rememberUpdatedState(onDrawn)
    val currentOnHighlightTap by rememberUpdatedState(onHighlightTap)
    val currentOnTap by rememberUpdatedState(onTap)

    /** Toque na tela → ponto na página sem zoom (desfaz o graphicsLayer). */
    fun untransform(p: Offset): Offset {
        val center = Offset(size.width / 2f, size.height / 2f)
        return center + (p - center - offset) / scale
    }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(drawMode) {
                if (drawMode) {
                    detectDragGestures(
                        onDragStart = { dragStart = untransform(it); dragEnd = dragStart },
                        onDrag = { change, _ -> dragEnd = untransform(change.position) },
                        onDragEnd = {
                            val a = dragStart
                            val b = dragEnd
                            dragStart = null
                            dragEnd = null
                            if (a != null && b != null) PageGeometry.toPageRect(currentImage, a, b)?.let(currentOnDrawn)
                        },
                        onDragCancel = { dragStart = null; dragEnd = null },
                    )
                } else {
                    detectTapGestures(
                        onDoubleTap = {
                            if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                        },
                        onTap = {
                            val hit = PageGeometry.hit(currentHighlights, currentImage, untransform(it))
                            if (hit != null) currentOnHighlightTap(hit) else currentOnTap(it, size)
                        },
                    )
                }
            }
            .transformable(transform, canPan = { scale > 1f }, enabled = !drawMode),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap == null) {
            CircularProgressIndicator()
        } else {
            val layer = Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            }
            Image(
                bitmap = bitmap,
                contentDescription = "Página ${index + 1}",
                contentScale = ContentScale.Fit,
                modifier = layer,
            )
            val a = dragStart
            val b = dragEnd
            val preview = if (a != null && b != null) androidx.compose.ui.geometry.Rect(
                minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y),
            ) else null
            if (highlights.isNotEmpty() || preview != null) HighlightsCanvas(highlights, image, preview, layer)
        }
    }
}

// ---------------------------------------------------------------- Modo vertical (webtoon)

@OptIn(FlowPreview::class)
@Composable
private fun WebtoonView(vm: PageReaderViewModel, ready: PageReaderState.Ready, onTap: () -> Unit, marks: PageMarks) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = ready.start.page - 1)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = constraints.maxWidth

        fun itemHeightPx(index: Int): Int {
            val s = ready.sizes[index]
            return (widthPx.toLong() * s.height / s.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
        }

        // Restaura a fração rolada da página do topo (pageProgression, SPEC 6.2).
        LaunchedEffect(Unit) {
            val index = ready.start.page - 1
            listState.scrollToItem(index, (ready.start.pageProgression * itemHeightPx(index)).roundToInt())
        }
        LaunchedEffect(listState) {
            vm.jumps.collect { jump ->
                val index = jump.page - 1
                listState.scrollToItem(index, (jump.pageProgression * itemHeightPx(index)).roundToInt())
            }
        }
        LaunchedEffect(listState) {
            snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
                .debounce(400)
                .collect { (index, offsetPx) ->
                    val fraction = (offsetPx.toDouble() / itemHeightPx(index)).coerceIn(0.0, 1.0)
                    vm.onPageVisible(index + 1, fraction)
                }
        }

        LazyColumn(
            state = listState,
            // No modo destaque a lista para de rolar, para o arraste desenhar a região.
            userScrollEnabled = !marks.drawMode,
            modifier = Modifier.fillMaxSize(),
        ) {
            items(count = ready.source.pageCount, key = { it }) { index ->
                val s = ready.sizes[index]
                val bitmap = rememberPageBitmap(vm, index, widthPx)
                val highlights = vm.highlightsOn(marks.annotations, ready, index + 1)
                var itemSize by remember { mutableStateOf(IntSize.Zero) }
                var dragStart by remember { mutableStateOf<Offset?>(null) }
                var dragEnd by remember { mutableStateOf<Offset?>(null) }
                // A caixa tem a proporção da página: a imagem ocupa tudo.
                val image = androidx.compose.ui.geometry.Rect(0f, 0f, itemSize.width.toFloat(), itemSize.height.toFloat())
                val currentImage by rememberUpdatedState(image)
                val currentHighlights by rememberUpdatedState(highlights)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(s.width.toFloat() / s.height.coerceAtLeast(1))
                        .onSizeChanged { itemSize = it }
                        .pointerInput(marks.drawMode) {
                            if (marks.drawMode) {
                                detectDragGestures(
                                    onDragStart = { dragStart = it; dragEnd = it },
                                    onDrag = { change, _ -> dragEnd = change.position },
                                    onDragEnd = {
                                        val a = dragStart
                                        val b = dragEnd
                                        dragStart = null
                                        dragEnd = null
                                        if (a != null && b != null) PageGeometry.toPageRect(currentImage, a, b)?.let { marks.onDrawn(index + 1, it) }
                                    },
                                    onDragCancel = { dragStart = null; dragEnd = null },
                                )
                            } else {
                                detectTapGestures(onTap = {
                                    val hit = PageGeometry.hit(currentHighlights, currentImage, it)
                                    if (hit != null) marks.onHighlightTap(hit) else onTap()
                                })
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap == null) {
                        CircularProgressIndicator()
                    } else {
                        Image(bitmap, "Página ${index + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.FillWidth)
                        val a = dragStart
                        val b = dragEnd
                        val preview = if (a != null && b != null) androidx.compose.ui.geometry.Rect(
                            minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y),
                        ) else null
                        if (highlights.isNotEmpty() || preview != null) {
                            HighlightsCanvas(highlights, image, preview, Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberPageBitmap(vm: PageReaderViewModel, index: Int, width: Int): ImageBitmap? {
    val bitmap by produceState<ImageBitmap?>(null, index, width) {
        value = runCatching { vm.bitmap(index, width).asImageBitmap() }.getOrNull()
    }
    return bitmap
}

// ---------------------------------------------------------------- Barras e diálogos

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderTopBar(
    vm: PageReaderViewModel,
    ready: PageReaderState.Ready,
    onBack: () -> Unit,
    onContents: () -> Unit,
    bookmarked: Boolean,
    drawMode: Boolean,
    onToggleDraw: () -> Unit,
    onAnnotations: () -> Unit,
) {
    var modeMenu by remember { mutableStateOf(false) }
    TopAppBar(
        title = {
            Column {
                Text(ready.publication.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                partLabel(ready.file)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") }
        },
        actions = {
            if (vm.annotationsEnabled) {
                IconButton(onClick = vm::toggleBookmark) {
                    Icon(
                        if (bookmarked) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                        if (bookmarked) "Tirar marcador" else "Marcar esta página",
                    )
                }
                IconButton(onClick = onToggleDraw) {
                    Icon(Icons.Filled.BorderColor, if (drawMode) "Sair do modo destaque" else "Destacar região", tint = if (drawMode) Color(0xFFFFE066) else Color.White)
                }
                IconButton(onClick = onAnnotations) { Icon(Icons.Filled.Bookmarks, "Marcadores e anotações") }
            }
            IconButton(onClick = onContents) { Icon(Icons.Filled.FormatListBulleted, "Capítulos") }
            Box {
                IconButton(onClick = { modeMenu = true }) { Icon(Icons.Filled.ViewDay, "Modo de leitura") }
                DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                    listOf(
                        ReaderMode.LTR to "Esquerda → direita",
                        ReaderMode.RTL to "Direita → esquerda (mangá)",
                        ReaderMode.VERTICAL to "Rolagem vertical (webtoon)",
                    ).forEach { (mode, label) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            leadingIcon = { RadioButton(selected = ready.mode == mode, onClick = null) },
                            onClick = { modeMenu = false; vm.setMode(mode) },
                        )
                    }
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Black.copy(alpha = 0.75f),
            titleContentColor = Color.White,
            navigationIconContentColor = Color.White,
            actionIconContentColor = Color.White,
        ),
    )
}

@Composable
private fun ReaderBottomBar(vm: PageReaderViewModel, ready: PageReaderState.Ready, page: Int, onAddNote: (() -> Unit)?) {
    val total = ready.source.pageCount
    var dragging by remember(page) { mutableStateOf<Float?>(null) }
    Surface(color = Color.Black.copy(alpha = 0.75f), contentColor = Color.White) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (total > 1) {
                // No mangá o slider também anda da direita para a esquerda.
                val direction = if (ready.mode == ReaderMode.RTL) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Slider(
                        value = dragging ?: page.toFloat(),
                        onValueChange = { dragging = it },
                        onValueChangeFinished = { dragging?.let { vm.jumpTo(it.roundToInt()) }; dragging = null },
                        valueRange = 1f..total.toFloat(),
                    )
                }
            }
            val shown = dragging?.roundToInt() ?: page
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Página $shown de $total", style = MaterialTheme.typography.bodyMedium)
                if (ready.sequence.size > 1) {
                    Text("Parte ${ready.partIndex + 1} de ${ready.sequence.size}", style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (onAddNote != null) {
                TextButton(onClick = onAddNote) { Text("Nota nesta página", color = Color.White) }
            }
        }
    }
}

@Composable
private fun NextPartCard(vm: PageReaderViewModel, ready: PageReaderState.Ready) {
    val next = ready.sequence[ready.partIndex + 1]
    val downloads by vm.downloads.collectAsState()
    val state = downloads[next.id]
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(12.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Fim de ${partLabel(ready.file) ?: "esta parte"}", style = MaterialTheme.typography.titleSmall)
            Text("Próximo: ${partLabel(next) ?: "parte ${ready.partIndex + 2}"}", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.size(8.dp))
            when (state) {
                is DownloadState.Running -> {
                    val fraction = state.fraction
                    if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else -> Button(onClick = { vm.openPart(ready.partIndex + 1) }) {
                    Text(if (LocalContext.current.container.downloads.isDownloaded(next.id)) "Ler próximo" else "Baixar e ler")
                }
            }
            if (state is DownloadState.Failed) Text(state.message, color = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContentsSheet(vm: PageReaderViewModel, ready: PageReaderState.Ready, page: Int, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            // Forma A: capítulos dentro do arquivo aberto.
            if (ready.file.chapters.isNotEmpty()) {
                item { Text("Capítulos", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp)) }
                itemsIndexed(ready.file.chapters) { i, chapter ->
                    val start = chapter.page ?: return@itemsIndexed
                    val end = ready.file.chapters.getOrNull(i + 1)?.page ?: Int.MAX_VALUE
                    ListItem(
                        headlineContent = { Text(chapterTitle(chapter.number, chapter.title, i + 1)) },
                        supportingContent = { Text("Página $start") },
                        trailingContent = { if (page in start until end) Icon(Icons.Filled.CheckCircle, "Atual") },
                        modifier = Modifier.clickable { vm.jumpTo(start); onDismiss() },
                    )
                }
            }
            // Forma B: um arquivo por capítulo.
            if (ready.sequence.size > 1) {
                item { Text("Partes", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp)) }
                itemsIndexed(ready.sequence) { i, file ->
                    val downloaded = context.container.downloads.isDownloaded(file.id)
                    ListItem(
                        headlineContent = { Text(partLabel(file) ?: "Parte ${i + 1}") },
                        supportingContent = { file.pages?.let { Text("$it páginas") } },
                        trailingContent = {
                            when {
                                i == ready.partIndex -> Icon(Icons.Filled.CheckCircle, "Atual")
                                !downloaded -> Icon(Icons.Filled.Download, "Não baixado")
                            }
                        },
                        modifier = Modifier.clickable { if (i != ready.partIndex) vm.openPart(i); onDismiss() },
                    )
                }
            }
            if (ready.file.chapters.isEmpty() && ready.sequence.size <= 1) {
                item { Text("Este arquivo não tem lista de capítulos.", modifier = Modifier.padding(16.dp)) }
            }
        }
    }
}

@Composable
private fun RemotePositionDialog(remote: Progress, ready: PageReaderState.Ready, vm: PageReaderViewModel) {
    val part = ready.sequence.firstOrNull { it.id == remote.fileId }
    val where = buildString {
        val page = remote.locator.page
        if (page != null) append("a página $page") else append("${(remote.locator.progression * 100).roundToInt()}%")
        if (part != null && part.id != ready.file.id) partLabel(part)?.let { append(" de $it") }
    }
    AlertDialog(
        onDismissRequest = vm::declineRemote,
        title = { Text("Leitura em outro dispositivo") },
        text = { Text("Você leu até $where em outro dispositivo. Ir para lá?") },
        confirmButton = { TextButton(onClick = vm::acceptRemote) { Text("Ir para lá") } },
        dismissButton = { TextButton(onClick = vm::declineRemote) { Text("Ficar aqui") } },
    )
}

fun partLabel(file: PubFile): String? {
    val part = file.part ?: return null
    return chapterTitle(part.number, part.title, part.index)
}

fun chapterTitle(number: Double?, title: String?, fallbackIndex: Int): String {
    val n = number?.let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }
    return when {
        n != null && title != null -> "Capítulo $n: $title"
        n != null -> "Capítulo $n"
        title != null -> title
        else -> "Capítulo $fallbackIndex"
    }
}

/** Esconde as barras do sistema enquanto o leitor está aberto. */
@Composable
private fun ImmersiveMode() {
    val activity = LocalContext.current as? Activity ?: return
    androidx.compose.runtime.DisposableEffect(Unit) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) }
    }
}
