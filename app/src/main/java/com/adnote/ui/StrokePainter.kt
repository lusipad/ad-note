package com.adnote.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import com.adnote.ink.StrokeGeometry
import com.adnote.model.Page
import com.adnote.model.PenType
import com.adnote.model.Stroke
import com.adnote.pen.DeviceDetector
import com.adnote.pen.ScreenCategory

/**
 * 在 Android Canvas 上绘制笔画（墨水屏 4 阶原生优化版）。
 *
 * - 当 [einkDisplayMode] 为 true（墨水屏屏幕与缩略图渲染）时：
 *   1. 禁止使用半透明 Alpha 产生 Bayer 抖动麻点与交叉黑斑；
 *   2. 荧光笔采用实色浅银灰 `#D4D4D8` 配合正片叠底（MULTIPLY）渲染在文字下层，黑字锐利清晰、高亮带干净醒目；
 *   3. 铅笔采用实色石墨炭灰 `#404040`（无半透明叠黑），语义红/蓝/绿批注笔映射为高对比深炭 `#1F2937`；
 * - 当 [einkDisplayMode] 为 false（导出彩色 PDF / PNG 或普通彩屏显示）时：
 *   完整保留原始 RGB 色彩与半透明叠加效果。
 */
class StrokePainter(
    private val einkDisplayMode: Boolean = DeviceDetector.detect().screenCategory == ScreenCategory.EINK,
) {

    private val fillPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val linePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isAntiAlias = true
    }
    private val multiplyXfer = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)

    private val pathCache = object : LinkedHashMap<String, Pair<Stroke, Path>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Stroke, Path>>?) = size > MAX_CACHED_PATHS
    }

    fun drawAll(canvas: Canvas, strokes: List<Stroke>) {
        val (highlighters, normalStrokes) = strokes.partition { it.pen == PenType.HIGHLIGHTER }
        for (s in highlighters) draw(canvas, s)
        for (s in normalStrokes) draw(canvas, s)
    }

    fun draw(canvas: Canvas, stroke: Stroke) {
        if (stroke.points.isEmpty()) return

        val color: Int
        val alpha: Int
        var useMultiply = false

        if (einkDisplayMode) {
            when (stroke.pen) {
                PenType.HIGHLIGHTER -> {
                    color = EINK_HIGHLIGHTER_GRAY
                    alpha = 255
                    useMultiply = true
                }
                PenType.PENCIL -> {
                    color = EINK_PENCIL_CHARCOAL
                    alpha = 255
                }
                else -> {
                    color = mapToEinkInkColor(stroke.color)
                    alpha = 255
                }
            }
        } else {
            color = parseColor(stroke.color)
            alpha = (stroke.pen.opacity * 255).toInt().coerceIn(0, 255)
        }

        if (stroke.pen.constantWidth && stroke.points.size > 1) {
            linePaint.color = color
            linePaint.alpha = alpha
            linePaint.strokeWidth = stroke.width
            linePaint.xfermode = if (useMultiply) multiplyXfer else null
            val path = cachedPath(stroke)
            if (path != null) canvas.drawPath(path, linePaint)
            linePaint.xfermode = null
            return
        }

        fillPaint.color = color
        fillPaint.alpha = alpha
        fillPaint.xfermode = if (useMultiply) multiplyXfer else null
        val outline = cachedPath(stroke)
        if (outline != null) {
            canvas.drawPath(outline, fillPaint)
        } else {
            val pt = stroke.points[0]
            canvas.drawCircle(pt.x, pt.y, StrokeGeometry.dotRadius(stroke), fillPaint)
        }
        fillPaint.xfermode = null
    }

    private fun cachedPath(stroke: Stroke): Path? {
        pathCache[stroke.id]?.let { (s, p) -> if (s === stroke) return p }
        val p = buildPath(stroke) ?: return null
        pathCache[stroke.id] = stroke to p
        return p
    }

    private fun buildPath(stroke: Stroke): Path? {
        if (stroke.pen.constantWidth) {
            val line = StrokeGeometry.centerline(stroke)
            if (line.size < 2) return null
            return Path().apply {
                moveTo(line[0].x, line[0].y)
                if (line.size == 2) {
                    lineTo(line[1].x, line[1].y)
                } else {
                    for (i in 1 until line.size - 1) {
                        val midX = (line[i].x + line[i + 1].x) / 2f
                        val midY = (line[i].y + line[i + 1].y) / 2f
                        quadTo(line[i].x, line[i].y, midX, midY)
                    }
                    lineTo(line.last().x, line.last().y)
                }
            }
        }
        val outline = StrokeGeometry.outline(stroke)
        if (outline.isEmpty()) return null
        val pts = stroke.points
        val startPt = pts.firstOrNull()
        val endPt = pts.lastOrNull()
        val halfSize = outline.size / 2

        return Path().apply {
            fillType = Path.FillType.WINDING
            moveTo(outline[0].x, outline[0].y)
            if (halfSize < 2 || startPt == null || endPt == null) {
                for (i in 1 until outline.size) lineTo(outline[i].x, outline[i].y)
            } else {
                for (i in 1 until halfSize - 1) {
                    val midX = (outline[i].x + outline[i + 1].x) / 2f
                    val midY = (outline[i].y + outline[i + 1].y) / 2f
                    quadTo(outline[i].x, outline[i].y, midX, midY)
                }
                lineTo(outline[halfSize - 1].x, outline[halfSize - 1].y)
                quadTo(endPt.x, endPt.y, outline[halfSize].x, outline[halfSize].y)

                for (i in halfSize + 1 until outline.size - 1) {
                    val midX = (outline[i].x + outline[i + 1].x) / 2f
                    val midY = (outline[i].y + outline[i + 1].y) / 2f
                    quadTo(outline[i].x, outline[i].y, midX, midY)
                }
                lineTo(outline.last().x, outline.last().y)
                quadTo(startPt.x, startPt.y, outline[0].x, outline[0].y)
            }
            close()
        }
    }

    /** 绘制一整页（底纹 + 笔迹）到 [canvas]，用于缩略图。 */
    fun drawPage(canvas: Canvas, page: Page, drawTemplate: Boolean = true) {
        if (drawTemplate) {
            PageTemplateRenderer.render(canvas, page.template, page.backgroundColor, page.width, page.height)
        }
        drawAll(canvas, page.strokes)
    }

    companion object {
        private const val MAX_CACHED_PATHS = 8_000

        /** 墨水屏荧光笔高亮灰度（清爽浅银灰，正片叠底不遮黑字、不产麻点） */
        const val EINK_HIGHLIGHTER_GRAY = 0xFFD4D4D8.toInt()

        /** 墨水屏铅笔实色石墨灰 */
        const val EINK_PENCIL_CHARCOAL = 0xFF404040.toInt()

        /** 将彩色或旧版粉笔白映射为墨水屏白纸上清晰锐利的 4 阶实色灰黑 */
        fun mapToEinkInkColor(hex: String?): Int {
            if (hex.isNullOrBlank()) return Color.BLACK
            return when (hex.uppercase()) {
                "#000000", "#09090B", "#111827", "#F9FAFB", "#FFFFFF" -> Color.BLACK
                "#4B5563", "#6B7280", "#52525B" -> 0xFF52525B.toInt()
                else -> 0xFF1F2937.toInt() // 批注红/商务蓝/森林绿等在屏端呈现沉稳深炭色，与纯黑主笔微区分且极清晰
            }
        }

        fun parseColor(hex: String?): Int {
            if (hex.isNullOrBlank()) return Color.BLACK
            return try {
                Color.parseColor(hex)
            } catch (_: Exception) {
                Color.BLACK
            }
        }
    }
}
