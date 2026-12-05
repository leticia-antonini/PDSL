package dev.pdsl.reader.reader.page

import android.util.Size
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.IntSize
import dev.pdsl.reader.data.Annotation
import dev.pdsl.reader.reader.annotationColor
import kotlin.math.max
import kotlin.math.min
import dev.pdsl.reader.data.Rect as PageRect

/**
 * Regiões de destaque em PDF e quadrinhos (SPEC 7.2): frações de 0 a 1 da página como é
 * exibida, com origem no canto superior esquerdo.
 */
object PageGeometry {
    /** Onde a imagem da página fica dentro de uma caixa com `ContentScale.Fit`. */
    fun fittedRect(box: IntSize, page: Size): Rect {
        if (box.width <= 0 || box.height <= 0 || page.width <= 0 || page.height <= 0) return Rect.Zero
        val scale = min(box.width.toFloat() / page.width, box.height.toFloat() / page.height)
        val w = page.width * scale
        val h = page.height * scale
        val left = (box.width - w) / 2f
        val top = (box.height - h) / 2f
        return Rect(left, top, left + w, top + h)
    }

    /** Arraste de [a] até [b] (na caixa) → região da página, recortada aos limites. `null` se for pequena demais. */
    fun toPageRect(image: Rect, a: Offset, b: Offset): PageRect? {
        if (image.width <= 0f || image.height <= 0f) return null
        fun fx(x: Float) = ((x - image.left) / image.width).coerceIn(0f, 1f).toDouble()
        fun fy(y: Float) = ((y - image.top) / image.height).coerceIn(0f, 1f).toDouble()
        val x0 = min(fx(a.x), fx(b.x))
        val x1 = max(fx(a.x), fx(b.x))
        val y0 = min(fy(a.y), fy(b.y))
        val y1 = max(fy(a.y), fy(b.y))
        if (x1 - x0 < 0.01 || y1 - y0 < 0.005) return null
        return PageRect(round4(x0), round4(y0), round4(x1 - x0).coerceAtMost(1 - round4(x0)), round4(y1 - y0).coerceAtMost(1 - round4(y0)))
    }

    fun toBox(image: Rect, r: PageRect): Rect = Rect(
        left = image.left + (r.x * image.width).toFloat(),
        top = image.top + (r.y * image.height).toFloat(),
        right = image.left + ((r.x + r.w) * image.width).toFloat(),
        bottom = image.top + ((r.y + r.h) * image.height).toFloat(),
    )

    /** Destaque tocado em [point], se houver (com uma pequena folga para o dedo). */
    fun hit(highlights: List<Annotation>, image: Rect, point: Offset, slop: Float = 12f): Annotation? =
        highlights.lastOrNull { a -> a.rects.orEmpty().any { toBox(image, it).inflate(slop).contains(point) } }

    private fun round4(v: Double) = Math.round(v * 10_000) / 10_000.0
}

/** Desenha os destaques de uma página e, no modo destaque, o retângulo sendo arrastado. */
@Composable
fun HighlightsCanvas(highlights: List<Annotation>, image: Rect, preview: Rect?, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        highlights.forEach { a ->
            val color = annotationColor(a.color)
            a.rects.orEmpty().forEach { r ->
                val box = PageGeometry.toBox(image, r)
                when (a.style) {
                    "underline" -> drawLine(color, Offset(box.left, box.bottom), Offset(box.right, box.bottom), strokeWidth = 4f)
                    "strikeout" -> drawLine(color, Offset(box.left, box.center.y), Offset(box.right, box.center.y), strokeWidth = 4f)
                    else -> drawRect(color.copy(alpha = 0.38f), box.topLeft, box.size)
                }
            }
        }
        if (preview != null) {
            drawRect(Color(0xFFFFE066).copy(alpha = 0.3f), preview.topLeft, preview.size)
            drawRect(Color(0xFFFFC300), preview.topLeft, preview.size, style = Stroke(width = 3f))
        }
    }
}
