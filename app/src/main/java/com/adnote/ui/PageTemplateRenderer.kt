package com.adnote.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import com.adnote.model.PageTemplate
import com.adnote.model.PaperPresets
import com.adnote.pen.DeviceDetector
import com.adnote.pen.ScreenCategory
import com.adnote.template.TemplateDot
import com.adnote.template.TemplateLayout
import com.adnote.template.TemplateLine
import com.adnote.template.TemplateRect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round

/**
 * 笔记本底纹渲染器（墨水屏像素中心栅格对齐版）。
 *
 * 针对电子墨水屏的物理像素特性：
 * 1. 屏幕端强制使用原生纯白底色 `#FFFFFF`（即便旧笔记曾设为暗黑/彩色纸底，屏端也杜绝全屏反相残影与底色抖动噪点）；
 * 2. 所有水平线与垂直线的坐标强制对齐到物理像素中心 `round(v) + 0.5f`，关闭正交直线抗锯齿发散，
 *    线宽取清晰整数阶梯，使横线、方格、田字格在墨水屏上呈现激光印刷般的锐利度。
 */
object PageTemplateRenderer {

    private val crispAxisPaint = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = false
    }

    private val smoothDiagPaint = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    private val dashedPaint = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = false
    }

    private val fillPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val colorCache = HashMap<String, Int>()

    @Synchronized
    fun render(
        canvas: Canvas,
        template: PageTemplate,
        backgroundColorHex: String,
        width: Int,
        height: Int,
        minLine: Float = 0f,
        forExport: Boolean = false,
    ) {
        val isEink = !forExport && DeviceDetector.detect().screenCategory == ScreenCategory.EINK
        val paper = PaperPresets.find(backgroundColorHex)
        val bgColor = if (isEink) Color.WHITE else color(paper.hex)
        canvas.drawColor(bgColor)
        renderLines(canvas, template, if (isEink) "#FFFFFF" else backgroundColorHex, width, height, minLine, isEink)
    }

    @Synchronized
    fun renderLines(
        canvas: Canvas,
        template: PageTemplate,
        backgroundColorHex: String,
        width: Int,
        height: Int,
        minLine: Float = 0f,
        pixelSnapEink: Boolean = DeviceDetector.detect().screenCategory == ScreenCategory.EINK,
    ) {
        if (template == PageTemplate.BLANK) return
        val floorWidth = max(minLine, 1.0f)

        dashedPaint.pathEffect = DashPathEffect(TemplateLayout.dashIntervals(width), 0f)
        val effectiveBg = if (pixelSnapEink) "#FFFFFF" else backgroundColorHex

        for (shape in TemplateLayout.build(template, effectiveBg, width, height)) {
            when (shape) {
                is TemplateLine -> {
                    val lineColor = if (pixelSnapEink) einkTemplateGray(shape.color) else color(shape.color)
                    val strokeW = if (pixelSnapEink && minLine <= 1.2f) {
                        snapStrokeWidth(shape.width)
                    } else {
                        max(shape.width, floorWidth)
                    }
                    val isAxisAligned = abs(shape.x1 - shape.x2) < 0.05f || abs(shape.y1 - shape.y2) < 0.05f
                    if (pixelSnapEink && isAxisAligned) {
                        val p = if (shape.dashed) dashedPaint else crispAxisPaint
                        p.color = lineColor
                        p.strokeWidth = strokeW
                        val x1 = snapCoord(shape.x1, strokeW)
                        val y1 = snapCoord(shape.y1, strokeW)
                        val x2 = snapCoord(shape.x2, strokeW)
                        val y2 = snapCoord(shape.y2, strokeW)
                        canvas.drawLine(x1, y1, x2, y2, p)
                    } else {
                        val p = if (shape.dashed) dashedPaint else smoothDiagPaint
                        p.color = lineColor
                        p.strokeWidth = strokeW
                        canvas.drawLine(shape.x1, shape.y1, shape.x2, shape.y2, p)
                    }
                }
                is TemplateRect -> {
                    val rectColor = if (pixelSnapEink) einkTemplateGray(shape.color) else color(shape.color)
                    val strokeW = if (pixelSnapEink && minLine <= 1.2f) {
                        snapStrokeWidth(shape.width)
                    } else {
                        max(shape.width, floorWidth)
                    }
                    val p = if (pixelSnapEink) crispAxisPaint else smoothDiagPaint
                    p.color = rectColor
                    p.strokeWidth = strokeW
                    if (pixelSnapEink) {
                        canvas.drawRect(
                            snapCoord(shape.left, strokeW),
                            snapCoord(shape.top, strokeW),
                            snapCoord(shape.right, strokeW),
                            snapCoord(shape.bottom, strokeW),
                            p,
                        )
                    } else {
                        canvas.drawRect(shape.left, shape.top, shape.right, shape.bottom, p)
                    }
                }
                is TemplateDot -> {
                    fillPaint.color = if (pixelSnapEink) 0xFF52525B.toInt() else color(shape.color)
                    val r = max(shape.r, floorWidth / 2f)
                    val cx = if (pixelSnapEink) round(shape.cx) else shape.cx
                    val cy = if (pixelSnapEink) round(shape.cy) else shape.cy
                    canvas.drawCircle(cx, cy, r, fillPaint)
                }
            }
        }
    }

    private fun snapStrokeWidth(raw: Float): Float = when {
        raw >= 1.65f -> 2f
        else -> 1f
    }

    private fun snapCoord(v: Float, strokeW: Float): Float =
        if (strokeW.toInt() % 2 == 1) round(v) + 0.5f else round(v)

    /** 将模板色彩统一收敛到 16 级墨水屏上最干净不发虚的纯正灰阶 */
    private fun einkTemplateGray(hex: String): Int = when (hex.uppercase()) {
        "#374151", "#27272A" -> 0xFF27272A.toInt() // 强基准线（如拼音基线、复选框）
        "#B91C1C", "#7F1D1D" -> 0xFF52525B.toInt() // 装订线/稿纸格线
        "#8B929E" -> 0xFF737373.toInt()            // 辅助细格线/虚线
        else -> 0xFF52525B.toInt()                 // 常规主横线
    }

    private fun color(hex: String): Int = colorCache.getOrPut(hex) {
        try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            Color.WHITE
        }
    }
}
