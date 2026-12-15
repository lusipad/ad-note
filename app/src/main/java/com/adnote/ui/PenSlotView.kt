package com.adnote.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.adnote.R
import com.adnote.model.PenPreset
import com.adnote.model.PenType
import com.adnote.model.Tool
import kotlin.math.roundToInt

/**
 * 视觉化快捷画笔槽位（对标 Microsoft OneNote / GoodNotes 画笔库，专为墨水屏与彩屏双端精调）。
 *
 * 紧凑 44dp x 38dp 槽位内呈现三要素：
 * 1. 左侧：原生 Canvas 矢量笔尖图标（钢笔尖 / 圆珠笔 / 铅笔 / 毛笔 / 马克笔 / 斜头荧光笔）；
 * 2. 右侧：高对比墨水色点（带单字汉字色标，未激活配深色描边，激活态配纯白光环，在 16 级黑白墨水屏上依然清晰可辨）；
 * 3. 底部：等比例粗细横条（1.5dp..5dp），直观映射当前槽位笔宽。
 */
class PenSlotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private var boundPreset: PenPreset = PenPreset()
    private var boundActive: Boolean = false
    private var hasBound: Boolean = false

    private val nibStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val nibFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val dotLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val nibPath = Path()
    private val barRect = RectF()
    private val tmpRect = RectF()

    init {
        isClickable = true
        isFocusable = true
        setBackgroundResource(R.drawable.bg_pen_slot_idle)
    }

    fun bind(preset: PenPreset, active: Boolean) {
        if (hasBound && boundPreset == preset && boundActive == active) return
        hasBound = true
        boundPreset = preset
        boundActive = active
        isSelected = active

        setBackgroundResource(if (active) R.drawable.bg_pen_slot_active else R.drawable.bg_pen_slot_idle)

        val effectivePen = effectivePenType(preset)
        contentDescription = "快捷画笔：${effectivePen.displayName} ${Chips.shortColorLabel(preset.color)}"
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (44f * density).roundToInt()
        val desiredH = (38f * density).roundToInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val preset = boundPreset
        val active = boundActive
        val inkColor = if (active) Color.WHITE else INK_DARK
        val effectivePen = effectivePenType(preset)

        // 上半区域：左侧笔尖矢量图 + 右侧带高对比外环的墨水色点
        val topRowY = h * 0.37f
        val nibCenterX = w * 0.33f
        val dotCenterX = w * 0.69f

        drawPenNib(canvas, effectivePen, nibCenterX, topRowY, inkColor)
        drawColorSwatch(canvas, preset.color, dotCenterX, topRowY, active)

        // 底部区域：按笔宽等比例缩放的厚度胶囊条（1.5dp..5dp）
        val barHeightDp = widthToBarDp(preset)
        val barH = barHeightDp * density
        val barMarginX = w * 0.17f
        val barCenterY = h - 7.5f * density
        barRect.set(
            barMarginX,
            barCenterY - barH / 2f,
            w - barMarginX,
            barCenterY + barH / 2f,
        )
        barPaint.color = inkColor
        canvas.drawRoundRect(barRect, barH / 2f, barH / 2f, barPaint)
    }

    private fun effectivePenType(preset: PenPreset): PenType =
        if (preset.tool == Tool.HIGHLIGHTER) PenType.HIGHLIGHTER else preset.penType

    private fun widthToBarDp(preset: PenPreset): Float {
        return if (preset.tool == Tool.HIGHLIGHTER || preset.penType == PenType.HIGHLIGHTER) {
            val t = ((preset.width - 10f) / 20f).coerceIn(0f, 1f)
            3.2f + t * 1.8f
        } else {
            val t = ((preset.width - 1.2f) / 7.8f).coerceIn(0f, 1f)
            (1.5f + t * 3.1f).coerceIn(1.5f, 5.0f)
        }
    }

    private fun drawColorSwatch(canvas: Canvas, colorHex: String, cx: Float, cy: Float, active: Boolean) {
        val parsed = StrokePainter.parseColor(colorHex)
        val radius = 5.2f * density

        // 激活态绘制纯白外环光晕，确保深黑/深蓝墨点在黑底胶囊上依然醒目
        if (active) {
            dotRingPaint.color = Color.WHITE
            dotRingPaint.strokeWidth = 1.6f * density
            dotFillPaint.color = parsed
            canvas.drawCircle(cx, cy, radius, dotFillPaint)
            canvas.drawCircle(cx, cy, radius + 0.6f * density, dotRingPaint)
        } else {
            dotFillPaint.color = parsed
            canvas.drawCircle(cx, cy, radius, dotFillPaint)
            dotRingPaint.color = RING_IDLE
            dotRingPaint.strokeWidth = 1.0f * density
            canvas.drawCircle(cx, cy, radius, dotRingPaint)
        }

        // 在色点内绘制超小清晰单字色标，保障 16 级灰阶黑白墨水屏一眼辨色
        val lum = (0.299 * Color.red(parsed) + 0.587 * Color.green(parsed) + 0.114 * Color.blue(parsed)) / 255.0
        dotLabelPaint.color = if (lum > 0.60) INK_DARK else Color.WHITE
        dotLabelPaint.textSize = 6.6f * density
        val fm = dotLabelPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(Chips.shortColorLabel(colorHex), cx, baseline, dotLabelPaint)
    }

    private fun drawPenNib(canvas: Canvas, penType: PenType, cx: Float, cy: Float, color: Int) {
        val s = density
        nibStrokePaint.color = color
        nibStrokePaint.strokeWidth = 1.25f * s
        nibFillPaint.color = color

        canvas.save()
        canvas.translate(cx, cy)
        when (penType) {
            PenType.FOUNTAIN -> {
                // 经典菱形钢笔尖 + 中缝 + 气孔圆点
                nibPath.reset()
                nibPath.moveTo(0f, -5.8f * s)
                nibPath.lineTo(4.2f * s, -0.3f * s)
                nibPath.lineTo(2.7f * s, 5.4f * s)
                nibPath.lineTo(-2.7f * s, 5.4f * s)
                nibPath.lineTo(-4.2f * s, -0.3f * s)
                nibPath.close()
                canvas.drawPath(nibPath, nibStrokePaint)
                canvas.drawLine(0f, -5.5f * s, 0f, 0.2f * s, nibStrokePaint)
                canvas.drawCircle(0f, 0.7f * s, 1.05f * s, nibFillPaint)
            }
            PenType.BALLPOINT -> {
                // 利落圆锥笔头 + 滚珠圆点 + 笔颈横线
                nibPath.reset()
                nibPath.moveTo(0f, -5.6f * s)
                nibPath.lineTo(3.2f * s, 1.4f * s)
                nibPath.lineTo(3.2f * s, 5.4f * s)
                nibPath.lineTo(-3.2f * s, 5.4f * s)
                nibPath.lineTo(-3.2f * s, 1.4f * s)
                nibPath.close()
                canvas.drawPath(nibPath, nibStrokePaint)
                canvas.drawLine(-3.1f * s, 1.4f * s, 3.1f * s, 1.4f * s, nibStrokePaint)
                canvas.drawCircle(0f, -5.2f * s, 1.15f * s, nibFillPaint)
            }
            PenType.PENCIL -> {
                // 削尖木质多面铅笔头 + 实心石墨笔尖
                nibPath.reset()
                nibPath.moveTo(0f, -5.8f * s)
                nibPath.lineTo(3.6f * s, -0.4f * s)
                nibPath.lineTo(3.6f * s, 5.4f * s)
                nibPath.lineTo(-3.6f * s, 5.4f * s)
                nibPath.lineTo(-3.6f * s, -0.4f * s)
                nibPath.close()
                canvas.drawPath(nibPath, nibStrokePaint)
                canvas.drawLine(-3.4f * s, -0.4f * s, 3.4f * s, -0.4f * s, nibStrokePaint)
                canvas.drawLine(-1.2f * s, -0.4f * s, -1.2f * s, 5.4f * s, nibStrokePaint)
                canvas.drawLine(1.2f * s, -0.4f * s, 1.2f * s, 5.4f * s, nibStrokePaint)
                nibPath.reset()
                nibPath.moveTo(0f, -5.8f * s)
                nibPath.lineTo(1.5f * s, -3.4f * s)
                nibPath.lineTo(-1.5f * s, -3.4f * s)
                nibPath.close()
                canvas.drawPath(nibPath, nibFillPaint)
            }
            PenType.BRUSH -> {
                // 书画水滴收锋毛笔头 + 笔箍底座
                nibPath.reset()
                nibPath.moveTo(0f, -6.0f * s)
                nibPath.cubicTo(4.0f * s, -2.4f * s, 4.2f * s, 1.2f * s, 2.3f * s, 2.8f * s)
                nibPath.lineTo(-2.3f * s, 2.8f * s)
                nibPath.cubicTo(-4.2f * s, 1.2f * s, -4.0f * s, -2.4f * s, 0f, -6.0f * s)
                nibPath.close()
                canvas.drawPath(nibPath, nibFillPaint)
                tmpRect.set(-2.8f * s, 3.5f * s, 2.8f * s, 5.5f * s)
                canvas.drawRect(tmpRect, nibStrokePaint)
            }
            PenType.MARKER -> {
                // 平切宽头马克笔（实心斜切笔头 + 粗笔杆）
                nibPath.reset()
                nibPath.moveTo(-2.6f * s, -4.0f * s)
                nibPath.lineTo(2.6f * s, -5.8f * s)
                nibPath.lineTo(2.6f * s, -1.2f * s)
                nibPath.lineTo(-2.6f * s, -1.2f * s)
                nibPath.close()
                canvas.drawPath(nibPath, nibFillPaint)
                tmpRect.set(-4.0f * s, -1.0f * s, 4.0f * s, 5.4f * s)
                canvas.drawRect(tmpRect, nibStrokePaint)
            }
            PenType.HIGHLIGHTER -> {
                // 斜头宽幅荧光笔（镂空大斜切头 + 笔身宽标识带）
                nibPath.reset()
                nibPath.moveTo(-3.2f * s, -3.2f * s)
                nibPath.lineTo(3.2f * s, -5.8f * s)
                nibPath.lineTo(3.2f * s, -1.0f * s)
                nibPath.lineTo(-3.2f * s, -1.0f * s)
                nibPath.close()
                canvas.drawPath(nibPath, nibStrokePaint)
                tmpRect.set(-4.2f * s, -1.0f * s, 4.2f * s, 5.4f * s)
                canvas.drawRect(tmpRect, nibStrokePaint)
                tmpRect.set(-4.0f * s, 1.4f * s, 4.0f * s, 3.4f * s)
                canvas.drawRect(tmpRect, nibFillPaint)
            }
        }
        canvas.restore()
    }

    companion object {
        private val INK_DARK = Color.parseColor("#09090B")
        private val RING_IDLE = Color.parseColor("#27272A")
    }
}
