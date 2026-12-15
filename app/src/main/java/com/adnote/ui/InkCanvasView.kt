package com.adnote.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.adnote.ink.Affine
import com.adnote.ink.Ruler
import com.adnote.ink.Selection
import com.adnote.ink.SelectionOps
import com.adnote.ink.StrokeGeometry
import com.adnote.model.InkPoint
import com.adnote.model.Page
import com.adnote.model.PenType
import com.adnote.model.Stroke
import com.adnote.model.Viewport
import com.adnote.pen.DeviceDetector
import com.adnote.pen.EinkRefresher
import com.adnote.pen.ScreenCategory
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 墨水屏原生低延迟手写画布（2.0 脏矩形与笔手分离架构）。
 *
 * 核心设计：
 * 1. 纯白无噪点视口：画布四周外边距采用纯白 `#FFFFFF` + 锐利细黑纸张边界线，彻底消灭浅灰 Bayer 抖动底色；
 * 2. 脏矩形增量渲染：[addStroke]、[updatePage]、[setTransientStroke] 全部精确计算视图坐标脏矩形 `Rect` 并只执行局部重绘；
 * 3. 精准 180ms 笔手分离防误触：仅在笔尖实际接触屏幕期间及提笔后 180ms 内抑制手掌误触；
 *    笔尖悬停绝不锁死手指，且修复旧版开启「仅手写笔模式」反而禁用单指翻页与双指撤销的反转缺陷。
 */
class InkCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onSelectionTransformed(transform: Affine) {}
        fun onSelectionDismissed() {}
        fun onSwipe(direction: Int) {}
        fun onTap(pageX: Float, pageY: Float) {}
        fun onMultiFingerTap(fingers: Int) {}
        fun onViewportChanged(viewport: Viewport) {}
        fun onRulerMoved(ruler: Ruler) {}
    }

    var listener: Listener? = null
    var stylusOnly: Boolean = true

    private val isEink = DeviceDetector.detect().screenCategory == ScreenCategory.EINK
    private var page: Page? = null
    private var pdfBackground: Bitmap? = null
    private var renderer = PageRenderer(null)

    var viewport: Viewport = Viewport(1, 1, 1, 1)
        private set

    private var cache: Bitmap? = null
    private var cacheCanvas: Canvas? = null
    private var cacheViewport: Viewport? = null
    private var cacheDirty = true
    private var gesturing = false

    private var transientStroke: Stroke? = null
    private var prevTransientViewRect: Rect? = null
    private var lassoPoints: List<InkPoint> = emptyList()
    private var ruler: Ruler? = null
    private var spaceSplitY: Float? = null
    private var spaceDeltaY: Float = 0f
    private var prevSpaceViewRect: Rect? = null

    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorRadius = 0f
    private var hoverX = 0f
    private var hoverY = 0f
    private var hoverRadius = 0f

    private var selection: Selection = Selection.EMPTY
    private var selectionPage: Page? = null
    private var previewTransform: Affine? = null

    private val density = resources.displayMetrics.density
    private val pageMatrix = Matrix()
    private val cacheMatrix = Matrix()
    private val minimapRect = RectF()

    private val pageFramePaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#52525B")
        strokeWidth = max(1f, density)
        isAntiAlias = false
    }
    private val overlayStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#09090B")
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#09090B")
    }
    private val rulerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val minimapPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val overlayPath = Path()
    private val spaceBandFillPaint = Paint().apply {
        style = Paint.Style.FILL
        color = 0x18090B09
    }
    private val spaceDashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#09090B")
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }
    private val spaceHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#09090B")
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val spaceBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 1.5f * density
    }
    private val spaceBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        textSize = 12f * density
    }
    private val spaceBadgeRect = RectF()

    // region 公共接口

    fun setAssets(assets: BitmapAssets?) {
        renderer = PageRenderer(assets)
        invalidateContent()
    }

    fun setPage(page: Page, resetView: Boolean = true) {
        val old = this.page
        this.page = page
        transientStroke = null
        prevTransientViewRect = null
        lassoPoints = emptyList()
        spaceSplitY = null
        spaceDeltaY = 0f
        prevSpaceViewRect = null
        clearSelectionState()
        if (resetView || old == null || old.width != page.width || old.height != page.height) {
            viewport = Viewport(max(width, 1), max(height, 1), page.width, page.height).clamped()
        }
        invalidateContent()
    }

    fun getPage(): Page? = page

    /**
     * 替换当前页内容，返回受影响的视图局部脏矩形（若为全量刷新则返回 null）。
     */
    fun updatePage(page: Page, dirty: FloatArray? = null): Rect? {
        val old = this.page
        val c = cacheCanvas
        if (dirty != null && old != null && c != null && !cacheDirty && cacheViewport == viewport &&
            old.width == page.width && old.height == page.height && selection.isEmpty
        ) {
            this.page = page
            val l = max(dirty[0], 0f)
            val t = max(dirty[1], 0f)
            val r = min(dirty[2], page.width.toFloat())
            val b = min(dirty[3], page.height.toFloat())
            if (l < r && t < b) {
                c.save()
                c.concat(matrixFor(viewport, pageMatrix))
                c.clipRect(l, t, r, b)
                renderer.drawPage(c, page, pdfBackground, hidden = selection, minLine = 1f / viewport.scale)
                c.restore()
                val viewDirty = pageBoundsToViewRect(floatArrayOf(l, t, r, b))
                invalidateDirty(viewDirty)
                return viewDirty
            }
            invalidate()
            return null
        }
        this.page = page
        if (old != null && (old.width != page.width || old.height != page.height)) {
            viewport = viewport.copy(pageW = page.width, pageH = page.height).clamped()
        }
        if (!selection.isEmpty) refreshSelectionPage()
        invalidateContent()
        return null
    }

    fun setStrokes(strokes: List<Stroke>) {
        page?.let { updatePage(it.copy(strokes = strokes)) }
    }

    fun setBackgroundBitmap(bitmap: Bitmap?) {
        pdfBackground = bitmap
        invalidateContent()
    }

    /**
     * 落笔写入缓存，返回该笔画对应的视图局部脏矩形（用于 EPD 局部重绘）。
     */
    fun addStroke(stroke: Stroke): Rect {
        val prevTransient = prevTransientViewRect
        transientStroke = null
        prevTransientViewRect = null

        val p = page ?: return Rect(0, 0, width, height)
        page = p.copy(strokes = p.strokes + stroke)

        val strokeViewRect = pageBoundsToViewRect(StrokeGeometry.bounds(stroke))
        val c = cacheCanvas
        val topLayer = p.layers.lastOrNull { it.visible }?.id
        if (!cacheDirty && c != null && cacheViewport == viewport &&
            stroke.layer == topLayer && stroke.pen != PenType.HIGHLIGHTER
        ) {
            c.save()
            c.concat(matrixFor(viewport, pageMatrix))
            c.clipRect(0f, 0f, p.width.toFloat(), p.height.toFloat())
            renderer.drawStroke(c, stroke)
            c.restore()
        } else {
            // 荧光笔需要垫在普通笔画下层，触发缓存重算但屏幕只刷新脏区
            cacheDirty = true
        }

        val combined = if (prevTransient != null) {
            Rect(strokeViewRect).apply { union(prevTransient) }
        } else {
            strokeViewRect
        }
        invalidateDirty(combined)
        return combined
    }

    fun setTransientStroke(stroke: Stroke?) {
        val prev = prevTransientViewRect
        transientStroke = stroke
        val cur = stroke?.let { pageBoundsToViewRect(StrokeGeometry.bounds(it)) }
        prevTransientViewRect = cur
        val dirty = when {
            prev != null && cur != null -> Rect(prev).apply { union(cur) }
            cur != null -> cur
            prev != null -> prev
            else -> null
        }
        if (dirty != null) invalidateDirty(dirty) else invalidate()
    }

    fun setEraserCursor(x: Float, y: Float, radius: Float) {
        val prev = if (cursorRadius > 0f) circleViewRect(cursorX, cursorY, cursorRadius + 6f) else null
        cursorX = x; cursorY = y; cursorRadius = radius
        val cur = circleViewRect(x, y, radius + 6f)
        if (prev != null) cur.union(prev)
        invalidateDirty(cur)
    }

    fun hideEraserCursor() {
        if (cursorRadius <= 0f) return
        val prev = circleViewRect(cursorX, cursorY, cursorRadius + 6f)
        cursorRadius = 0f
        invalidateDirty(prev)
    }

    fun setHover(x: Float, y: Float, radius: Float) {
        val prev = if (hoverRadius > 0f) circleViewRect(hoverX, hoverY, hoverRadius + 6f) else null
        hoverX = x; hoverY = y; hoverRadius = max(radius, 3f / viewport.scale)
        val cur = circleViewRect(x, y, hoverRadius + 6f)
        if (prev != null) cur.union(prev)
        invalidateDirty(cur)
    }

    fun clearHover() {
        if (hoverRadius <= 0f) return
        val prev = circleViewRect(hoverX, hoverY, hoverRadius + 6f)
        hoverRadius = 0f
        invalidateDirty(prev)
    }

    fun setLassoPath(points: List<InkPoint>) {
        lassoPoints = points
        invalidate()
    }

    fun setRuler(r: Ruler?) {
        ruler = r
        invalidate()
    }

    fun getRuler(): Ruler? = ruler

    /**
     * 设置或更新 OneNote 风格垂直插入/收缩空间引导覆盖层。
     * 仅计算分割线、目标手柄线与中央胶囊覆盖的视图脏矩形并增量重绘，避免整画布闪屏。
     */
    fun setSpaceGuide(splitY: Float?, deltaY: Float = 0f) {
        val clampedDelta = if (splitY != null) deltaY else 0f
        if (spaceSplitY == splitY && (splitY == null || abs(spaceDeltaY - clampedDelta) < 0.5f)) {
            return
        }
        val prev = prevSpaceViewRect
        spaceSplitY = splitY
        spaceDeltaY = clampedDelta
        val cur = splitY?.let { spaceGuideViewRect(it, clampedDelta) }
        prevSpaceViewRect = cur
        val dirty = when {
            prev != null && cur != null -> Rect(prev).apply { union(cur) }
            cur != null -> cur
            prev != null -> prev
            else -> null
        }
        if (dirty != null) invalidateDirty(dirty)
    }

    fun clearSpaceGuide() = setSpaceGuide(null, 0f)

    fun setSelection(sel: Selection) {
        selection = sel
        previewTransform = null
        refreshSelectionPage()
        invalidateContent()
    }

    fun clearSelection() {
        if (selection.isEmpty) return
        clearSelectionState()
        invalidateContent()
    }

    val hasSelection: Boolean get() = !selection.isEmpty

    fun resetZoom() {
        applyViewport(viewport.reset(), notify = true)
    }

    fun setDiscreteZoom(targetZoom: Float) {
        val current = viewport.zoom
        if (abs(current - targetZoom) < 0.02f) return
        val factor = targetZoom / current.coerceAtLeast(0.1f)
        val next = if (targetZoom <= 1.01f) {
            viewport.reset()
        } else {
            viewport.zoomBy(factor, width / 2f, height / 2f)
        }
        applyViewport(next, notify = true)
        doAfterNextDraw { EinkRefresher.refreshCanvasPartial(this) }
    }

    /**
     * 获取小地图在【当前画布视图局部坐标系】中的矩形区域（供文石 TouchHelper 排除区使用）。
     * 修复旧版误加 getLocationOnScreen 导致坐标系偏移的缺陷。
     */
    fun getMinimapViewRect(): Rect? {
        if (!viewport.isZoomed || minimapRect.isEmpty) return null
        return Rect(
            minimapRect.left.toInt(),
            minimapRect.top.toInt(),
            ceil(minimapRect.right).toInt(),
            ceil(minimapRect.bottom).toInt(),
        )
    }

    private val afterDrawActions = ArrayList<Runnable>()

    fun doAfterNextDraw(action: Runnable) {
        afterDrawActions.add(action)
        invalidate()
    }

    fun toPage(points: List<InkPoint>): List<InkPoint> {
        val vp = viewport
        return points.map { it.copy(x = vp.toPageX(it.x), y = vp.toPageY(it.y)) }
    }

    /** 将页面坐标系下的包围盒 [minX, minY, maxX, maxY] 换算为视图局部坐标脏矩形。 */
    fun pageBoundsToViewRect(b: FloatArray): Rect {
        val vp = viewport
        val pad = (4f * density).toInt()
        val l = (floor(vp.toViewX(b[0])).toInt() - pad).coerceIn(0, max(width, 1))
        val t = (floor(vp.toViewY(b[1])).toInt() - pad).coerceIn(0, max(height, 1))
        val r = (ceil(vp.toViewX(b[2])).toInt() + pad).coerceIn(0, max(width, 1))
        val bot = (ceil(vp.toViewY(b[3])).toInt() + pad).coerceIn(0, max(height, 1))
        return Rect(l, t, r, bot)
    }

    private fun circleViewRect(px: Float, py: Float, r: Float): Rect =
        pageBoundsToViewRect(floatArrayOf(px - r, py - r, px + r, py + r))

    private fun invalidateDirty(r: Rect) {
        if (r.left < r.right && r.top < r.bottom) {
            @Suppress("DEPRECATION")
            invalidate(r.left, r.top, r.right, r.bottom)
        } else {
            invalidate()
        }
    }

    fun visiblePageRect(): Rect {
        val vp = viewport
        val p = page
        if (p == null || width <= 0 || height <= 0) return Rect(0, 0, width, height)
        return Rect(
            vp.toViewX(0f).toInt().coerceIn(0, width),
            vp.toViewY(0f).toInt().coerceIn(0, height),
            ceil(vp.toViewX(p.width.toFloat())).toInt().coerceIn(0, width),
            ceil(vp.toViewY(p.height.toFloat())).toInt().coerceIn(0, height),
        )
    }

    fun isOnPage(x: Float, y: Float, slop: Float = 0f): Boolean {
        val p = page ?: return false
        return x >= -slop && y >= -slop && x <= p.width + slop && y <= p.height + slop
    }

    fun wantsFinger(e: MotionEvent): Boolean =
        ruler?.contains(viewport.toPageX(e.x), viewport.toPageY(e.y)) == true ||
            (viewport.isZoomed && minimapRect.contains(e.x, e.y))

    fun toPageX(vx: Float) = viewport.toPageX(vx)
    fun toPageY(vy: Float) = viewport.toPageY(vy)

    // endregion

    private fun clearSelectionState() {
        selection = Selection.EMPTY
        selectionPage = null
        previewTransform = null
    }

    private fun refreshSelectionPage() {
        val p = page ?: return
        selectionPage = p.copy(
            strokes = p.strokes.filter { it.id in selection.strokes },
            texts = p.texts.filter { it.id in selection.texts },
            images = p.images.filter { it.id in selection.images },
        )
    }

    private fun invalidateContent() {
        cacheDirty = true
        invalidate()
    }

    private fun applyViewport(vp: Viewport, notify: Boolean) {
        if (vp == viewport) return
        viewport = vp
        if (notify) listener?.onViewportChanged(vp)
        invalidate()
    }

    private fun matrixFor(vp: Viewport, out: Matrix): Matrix {
        out.reset()
        out.setScale(vp.scale, vp.scale)
        out.postTranslate(-vp.panX, -vp.panY)
        return out
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val p = page
        viewport = if (p != null) Viewport(w, h, p.width, p.height).clamped() else Viewport(w, h, w, h)
        invalidateContent()
        if (p != null && oldw > 0 && oldh > 0) listener?.onViewportChanged(viewport)
    }

    private fun ensureCache() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        var bmp = cache
        if (bmp == null || bmp.width != w || bmp.height != h) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            cache = bmp
            cacheCanvas = Canvas(bmp)
            cacheDirty = true
        }
        if (!cacheDirty && (gesturing || cacheViewport == viewport)) return
        val c = cacheCanvas ?: return
        val marginBg = if (isEink) Color.WHITE else OUTSIDE_COLOR_LCD
        c.drawColor(marginBg)
        val p = page
        if (p != null) {
            c.save()
            c.concat(matrixFor(viewport, pageMatrix))
            c.clipRect(0f, 0f, p.width.toFloat(), p.height.toFloat())
            renderer.drawPage(
                c, p, pdfBackground,
                hidden = selection,
                minLine = 1f / viewport.scale,
            )
            c.restore()
            // 当页面未铺满视口时（如横向页或 PDF 比例不同），用锐利细线标示纸张边界，不铺灰雾底色
            val vr = visiblePageRect()
            if (vr.left > 1 || vr.top > 1 || vr.right < w - 1 || vr.bottom < h - 1) {
                c.drawRect(
                    vr.left.toFloat(),
                    vr.top.toFloat(),
                    vr.right.toFloat(),
                    vr.bottom.toFloat(),
                    pageFramePaint,
                )
            }
        }
        cacheViewport = viewport
        cacheDirty = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        ensureCache()
        val bmp = cache ?: return
        val cv = cacheViewport
        if (cv == null || cv == viewport) {
            canvas.drawBitmap(bmp, 0f, 0f, null)
        } else {
            canvas.drawColor(if (isEink) Color.WHITE else OUTSIDE_COLOR_LCD)
            val k = viewport.scale / cv.scale
            cacheMatrix.reset()
            cacheMatrix.setScale(k, k)
            cacheMatrix.postTranslate(cv.panX * k - viewport.panX, cv.panY * k - viewport.panY)
            canvas.drawBitmap(bmp, cacheMatrix, null)
        }

        val scale = viewport.scale
        canvas.save()
        canvas.concat(matrixFor(viewport, pageMatrix))

        val selPage = selectionPage
        if (selPage != null && !selection.isEmpty) {
            val tf = previewTransform
            if (tf != null) {
                SelectionOps.bounds(selPage, selection)?.let { b ->
                    drawTransformedWireframe(canvas, b, tf, scale)
                }
            } else {
                renderer.drawContent(canvas, selPage)
                SelectionOps.bounds(selPage, selection)?.let { b ->
                    drawSelectionFrame(canvas, b, scale)
                }
            }
        }

        transientStroke?.let { s ->
            val p = page
            canvas.save()
            if (p != null) canvas.clipRect(0f, 0f, p.width.toFloat(), p.height.toFloat())
            renderer.drawStroke(canvas, s)
            canvas.restore()
        }

        if (lassoPoints.size > 1) {
            setDashed(overlayStroke, scale)
            overlayPath.reset()
            overlayPath.moveTo(lassoPoints[0].x, lassoPoints[0].y)
            for (i in 1 until lassoPoints.size) overlayPath.lineTo(lassoPoints[i].x, lassoPoints[i].y)
            canvas.drawPath(overlayPath, overlayStroke)
        }

        ruler?.let { drawRuler(canvas, it, scale) }

        overlayStroke.pathEffect = null
        overlayStroke.strokeWidth = 1.5f * density / scale
        if (cursorRadius > 0f) canvas.drawCircle(cursorX, cursorY, cursorRadius, overlayStroke)
        if (hoverRadius > 0f) canvas.drawCircle(hoverX, hoverY, hoverRadius, overlayStroke)

        canvas.restore()

        if (!gesturing && viewport.zoom > 1.15f) {
            drawMinimap(canvas)
        } else if (!viewport.isZoomed) {
            minimapRect.setEmpty()
        }

        spaceSplitY?.let { split ->
            drawSpaceGuide(canvas, split, spaceDeltaY)
        }

        if (afterDrawActions.isNotEmpty()) {
            val actions = afterDrawActions.toList()
            afterDrawActions.clear()
            actions.forEach { post(it) }
        }
    }

    private fun drawMinimap(canvas: Canvas) {
        val p = page ?: return
        if (p.width <= 0 || p.height <= 0) return
        val maxSide = 92f * density
        val ratio = p.width.toFloat() / p.height.toFloat()
        val mapW = if (ratio >= 1f) maxSide else maxSide * ratio
        val mapH = if (ratio >= 1f) maxSide / ratio else maxSide
        val margin = 12f * density
        val left = width - mapW - margin
        val top = height - mapH - margin
        minimapRect.set(left, top, left + mapW, top + mapH)

        minimapPaint.style = Paint.Style.FILL
        minimapPaint.color = Color.WHITE
        canvas.drawRect(minimapRect, minimapPaint)
        minimapPaint.style = Paint.Style.STROKE
        minimapPaint.strokeWidth = 1.8f * density
        minimapPaint.color = Color.parseColor("#09090B")
        canvas.drawRect(minimapRect, minimapPaint)

        val vx0 = (viewport.toPageX(0f) / p.width).coerceIn(0f, 1f)
        val vy0 = (viewport.toPageY(0f) / p.height).coerceIn(0f, 1f)
        val vx1 = (viewport.toPageX(width.toFloat()) / p.width).coerceIn(0f, 1f)
        val vy1 = (viewport.toPageY(height.toFloat()) / p.height).coerceIn(0f, 1f)
        val vr = RectF(
            left + vx0 * mapW,
            top + vy0 * mapH,
            left + vx1 * mapW,
            top + vy1 * mapH,
        )
        minimapPaint.strokeWidth = 2.2f * density
        canvas.drawRect(vr, minimapPaint)
    }

    private fun spaceGuideViewRect(splitY: Float, deltaY: Float): Rect {
        val vr = visiblePageRect()
        val y0 = viewport.toViewY(splitY)
        val y1 = viewport.toViewY(splitY + deltaY)
        val pillMargin = 20f * density
        val maxH = max(height.toFloat(), pillMargin * 2f)
        val pillCy = y1.coerceIn(pillMargin, maxH - pillMargin)
        val padY = (24f * density).toInt()
        val padX = (10f * density).toInt()
        val minY = min(min(y0, y1), pillCy)
        val maxY = max(max(y0, y1), pillCy)
        val l = (vr.left - padX).coerceIn(0, max(width, 1))
        val t = (floor(minY).toInt() - padY).coerceIn(0, max(height, 1))
        val r = (vr.right + padX).coerceIn(0, max(width, 1))
        val b = (ceil(maxY).toInt() + padY).coerceIn(0, max(height, 1))
        return Rect(l, t, r, b)
    }

    private fun drawSpaceGuide(canvas: Canvas, splitY: Float, deltaY: Float) {
        val vr = visiblePageRect()
        val left = vr.left.toFloat()
        val right = vr.right.toFloat()
        if (right <= left || height <= 0) return

        val y0 = viewport.toViewY(splitY)
        val y1 = viewport.toViewY(splitY + deltaY)
        val bandTop = min(y0, y1)
        val bandBottom = max(y0, y1)

        canvas.save()
        canvas.clipRect(left, 0f, right, height.toFloat())

        if (bandBottom - bandTop > 2f * density) {
            if (!isEink) {
                canvas.drawRect(left, bandTop, right, bandBottom, spaceBandFillPaint)
            } else {
                val inset = 6f * density
                if (right - left > inset * 4f) {
                    canvas.drawLine(left + inset, bandTop, left + inset, bandBottom, spaceDashedPaint)
                    canvas.drawLine(right - inset, bandTop, right - inset, bandBottom, spaceDashedPaint)
                }
            }
        }

        // 起始分割位置：1.5dp 虚线
        canvas.drawLine(left, y0, right, y0, spaceDashedPaint)

        // 目标手柄位置：2dp 纯黑实线
        canvas.drawLine(left, y1, right, y1, spaceHandlePaint)

        // 手柄线左右两侧绘制上下双向折角箭头
        val arrowMargin = 22f * density
        val arrowHalfW = 4.5f * density
        val arrowOffset = 5.5f * density
        val arrowH = 4.0f * density
        if (right - left > arrowMargin * 4f) {
            drawUpDownChevrons(canvas, left + arrowMargin, y1, arrowHalfW, arrowOffset, arrowH)
            drawUpDownChevrons(canvas, right - arrowMargin, y1, arrowHalfW, arrowOffset, arrowH)
        }

        // 居中高对比纯黑胶囊标签
        val label = when {
            deltaY > 4f -> "+${deltaY.roundToInt()} px · 插入空间"
            deltaY < -4f -> "${deltaY.roundToInt()} px · 收缩空间"
            else -> "上下拖动以插入/收缩空间"
        }
        val textW = spaceBadgeTextPaint.measureText(label)
        val pillW = min(textW + 24f * density, max(right - left - 16f * density, 60f * density))
        val pillH = 26f * density
        val pillCx = (left + right) / 2f
        val pillMargin = 20f * density
        val pillCy = y1.coerceIn(pillMargin, max(height.toFloat() - pillMargin, pillMargin))

        spaceBadgeRect.set(
            pillCx - pillW / 2f,
            pillCy - pillH / 2f,
            pillCx + pillW / 2f,
            pillCy + pillH / 2f,
        )
        canvas.drawRoundRect(spaceBadgeRect, pillH / 2f, pillH / 2f, handleFill)
        canvas.drawRoundRect(spaceBadgeRect, pillH / 2f, pillH / 2f, spaceBadgeStrokePaint)

        val fm = spaceBadgeTextPaint.fontMetrics
        val baseline = pillCy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, pillCx, baseline, spaceBadgeTextPaint)

        canvas.restore()
    }

    private fun drawUpDownChevrons(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        halfW: Float,
        offset: Float,
        height: Float,
    ) {
        overlayPath.reset()
        overlayPath.moveTo(cx - halfW, cy - offset)
        overlayPath.lineTo(cx, cy - offset - height)
        overlayPath.lineTo(cx + halfW, cy - offset)
        overlayPath.moveTo(cx - halfW, cy + offset)
        overlayPath.lineTo(cx, cy + offset + height)
        overlayPath.lineTo(cx + halfW, cy + offset)
        canvas.drawPath(overlayPath, spaceHandlePaint)
    }

    private fun setDashed(p: Paint, scale: Float) {
        p.strokeWidth = 1.8f * density / scale
        p.pathEffect = DashPathEffect(floatArrayOf(8f * density / scale, 6f * density / scale), 0f)
    }

    private fun drawSelectionFrame(canvas: Canvas, b: FloatArray, scale: Float) {
        val pad = 8f * density / scale
        setDashed(overlayStroke, scale)
        canvas.drawRect(b[0] - pad, b[1] - pad, b[2] + pad, b[3] + pad, overlayStroke)
        overlayStroke.pathEffect = null
        val r = HANDLE_DP * density / scale / 2f
        canvas.drawRect(b[2] + pad - r, b[3] + pad - r, b[2] + pad + r, b[3] + pad + r, handleFill)
        val cx = (b[0] + b[2]) / 2f
        val ry = b[1] - pad - ROTATE_OFFSET_DP * density / scale
        canvas.drawLine(cx, b[1] - pad, cx, ry, overlayStroke)
        canvas.drawCircle(cx, ry, r, handleFill)
    }

    private fun drawTransformedWireframe(canvas: Canvas, b: FloatArray, tf: Affine, scale: Float) {
        val pad = 8f * density / scale
        val l = b[0] - pad; val t = b[1] - pad; val r = b[2] + pad; val bot = b[3] + pad
        overlayPath.reset()
        overlayPath.moveTo(tf.mapX(l, t), tf.mapY(l, t))
        overlayPath.lineTo(tf.mapX(r, t), tf.mapY(r, t))
        overlayPath.lineTo(tf.mapX(r, bot), tf.mapY(r, bot))
        overlayPath.lineTo(tf.mapX(l, bot), tf.mapY(l, bot))
        overlayPath.close()
        setDashed(overlayStroke, scale)
        canvas.drawPath(overlayPath, overlayStroke)
        overlayStroke.pathEffect = null
        val mx = (l + r) / 2f; val my = (t + bot) / 2f
        val cx = tf.mapX(mx, my); val cy = tf.mapY(mx, my)
        val cross = 6f * density / scale
        canvas.drawLine(cx - cross, cy, cx + cross, cy, overlayStroke)
        canvas.drawLine(cx, cy - cross, cx, cy + cross, overlayStroke)
    }

    private fun drawRuler(canvas: Canvas, r: Ruler, scale: Float) {
        val c = r.corners()
        overlayPath.reset()
        overlayPath.moveTo(c[0].first, c[0].second)
        for (i in 1 until 4) overlayPath.lineTo(c[i].first, c[i].second)
        overlayPath.close()
        canvas.drawPath(overlayPath, rulerFill)
        overlayStroke.pathEffect = null
        overlayStroke.strokeWidth = 2.0f * density / scale
        canvas.drawPath(overlayPath, overlayStroke)
        val ux = (c[1].first - c[0].first) / r.length
        val uy = (c[1].second - c[0].second) / r.length
        val nx = -uy; val ny = ux
        var a = 0f
        var i = 0
        overlayStroke.strokeWidth = 1f * density / scale
        while (a <= r.length) {
            val len = if (i % 5 == 0) r.width * 0.3f else r.width * 0.15f
            val x = c[0].first + ux * a; val y = c[0].second + uy * a
            canvas.drawLine(x, y, x + nx * len, y + ny * len, overlayStroke)
            a += 20f; i++
        }
        val badgeW = 64f * density / scale
        val badgeH = 22f * density / scale
        canvas.save()
        canvas.translate(r.cx, r.cy)
        canvas.rotate(Math.toDegrees(r.angle.toDouble()).toFloat())
        val rect = RectF(-badgeW / 2f, -badgeH / 2f, badgeW / 2f, badgeH / 2f)
        canvas.drawRoundRect(rect, badgeH / 2f, badgeH / 2f, handleFill)
        badgeTextPaint.textSize = 11f * density / scale
        val label = String.format(Locale.US, "%.1f°", r.angleDegrees)
        canvas.drawText(label, 0f, badgeTextPaint.textSize * 0.36f, badgeTextPaint)
        canvas.restore()
    }

    // region 手势与精准防误触状态机

    private enum class Mode { NONE, PAN, PINCH, MINIMAP, RULER, RULER_ROTATE, SEL_MOVE, SEL_SCALE, SEL_ROTATE }

    private var mode = Mode.NONE
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var maxPointers = 0
    private var travel = 0f
    private var pinchStartDist = 1f
    private var pinchStartVp: Viewport? = null
    private var focusStartX = 0f
    private var focusStartY = 0f
    private var lastAngle = 0f
    private var lastTapTime = 0L

    private var rejected = false
    private var panStarted = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop * 2f
    private var penDown = false
    private var lastPenUpUptime = 0L

    private var selStartX = 0f
    private var selStartY = 0f
    private var selPivotX = 0f
    private var selPivotY = 0f

    fun setPenDown(down: Boolean) {
        if (penDown && !down) {
            lastPenUpUptime = SystemClock.uptimeMillis()
        }
        penDown = down
    }

    fun isPenDown(): Boolean = penDown

    /** 笔尖实际在屏幕上，或刚刚提笔不超过 180ms（防止提笔瞬间贴屏手掌触发误撤销/误翻页，但不因悬停锁死手指）。 */
    private fun penActivelyWriting(): Boolean =
        penDown || (lastPenUpUptime > 0L && SystemClock.uptimeMillis() - lastPenUpUptime < PALM_POST_PEN_MS)

    private fun isPalm(e: MotionEvent): Boolean {
        val limit = PALM_DP * density
        if ((0 until e.pointerCount).any { idx ->
            e.getToolType(idx) == TOOL_TYPE_PALM ||
                (e.getTouchMajor(idx) > 0f && e.getTouchMajor(idx) > limit) ||
                e.getSize(idx) > 0.28f
        }) return true

        // 鱼际与小指同时大跨度压在屏幕上时拒绝识别为双指点击撤销
        if (e.pointerCount >= 2 && mode == Mode.NONE && distance(e) > MAX_MULTI_TAP_DIST_DP * density * 2.2f) {
            return true
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val tool = event.getToolType(0)
        val isStylus = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
        if (isStylus && selection.isEmpty) return false
        if (!isStylus && !selection.isEmpty && event.actionMasked == MotionEvent.ACTION_DOWN &&
            (isPalm(event) || penActivelyWriting())
        ) {
            rejected = true
        }
        if (!isStylus && rejected && mode == Mode.NONE) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) rejected = false
            return true
        }
        if (!selection.isEmpty && event.pointerCount == 1 &&
            (mode == Mode.NONE || mode == Mode.SEL_MOVE || mode == Mode.SEL_SCALE || mode == Mode.SEL_ROTATE)
        ) {
            return handleSelection(event)
        }
        return handleGesture(event)
    }

    fun handleGesture(e: MotionEvent): Boolean {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_DOWN) rejected = false
        if (!rejected && (isPalm(e) || penActivelyWriting())) rejectGesture()
        if (rejected) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                rejected = false
                mode = Mode.NONE
            }
            return true
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> startGesture(e)
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (mode == Mode.NONE || mode.isSelection()) startGesture(e)
                maxPointers = max(maxPointers, e.pointerCount)
                if (e.pointerCount == 2) {
                    if (mode == Mode.RULER) {
                        mode = Mode.RULER_ROTATE
                        lastAngle = angle(e)
                        EinkRefresher.enterFastInteractiveMode(this)
                    } else {
                        mode = Mode.PINCH
                        pinchStartDist = max(distance(e), 1f)
                        pinchStartVp = viewport
                        focusStartX = focusX(e); focusStartY = focusY(e)
                        gesturing = true
                        EinkRefresher.enterFastInteractiveMode(this)
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val x = e.getX(0); val y = e.getY(0)
                travel += abs(x - lastX) + abs(y - lastY)
                when (mode) {
                    Mode.MINIMAP -> panToMinimapPoint(x, y)
                    Mode.PAN -> if (e.pointerCount == 1 && (panStarted || hypot(x - downX, y - downY) > touchSlop)) {
                        panStarted = true
                        val vp = viewport
                        val next = when {
                            vp.isZoomed -> vp.panBy(x - lastX, y - lastY)
                            vp.scrollsVertically -> vp.panBy(0f, y - lastY)
                            else -> vp
                        }
                        if (next != vp) {
                            gesturing = true
                            EinkRefresher.enterFastInteractiveMode(this)
                            applyViewport(next, notify = false)
                        }
                    }
                    Mode.PINCH -> if (e.pointerCount >= 2) {
                        val start = pinchStartVp ?: viewport
                        val next = start.zoomBy(distance(e) / pinchStartDist, focusStartX, focusStartY)
                            .panBy(focusX(e) - focusStartX, focusY(e) - focusStartY)
                        applyViewport(next, notify = false)
                    }
                    Mode.RULER -> ruler?.let {
                        EinkRefresher.enterFastInteractiveMode(this)
                        ruler = it.moved((x - lastX) / viewport.scale, (y - lastY) / viewport.scale)
                        invalidate()
                    }
                    Mode.RULER_ROTATE -> if (e.pointerCount >= 2) ruler?.let {
                        EinkRefresher.enterFastInteractiveMode(this)
                        val a = angle(e)
                        ruler = it.rotated(a - lastAngle).withMagneticSnap()
                        lastAngle = a
                        invalidate()
                    }
                    else -> Unit
                }
                lastX = x; lastY = y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(remaining); lastY = e.getY(remaining)
                if (mode == Mode.PINCH && e.pointerCount - 1 < 2) mode = Mode.PAN
                if (mode == Mode.RULER_ROTATE && e.pointerCount - 1 < 2) mode = Mode.RULER
            }
            MotionEvent.ACTION_UP -> {
                finishGesture(e)
                mode = Mode.NONE
            }
            MotionEvent.ACTION_CANCEL -> {
                endViewportGesture()
                mode = Mode.NONE
            }
        }
        return true
    }

    private fun panToMinimapPoint(vx: Float, vy: Float) {
        val p = page ?: return
        if (minimapRect.isEmpty) return
        val rx = ((vx - minimapRect.left) / minimapRect.width()).coerceIn(0f, 1f)
        val ry = ((vy - minimapRect.top) / minimapRect.height()).coerceIn(0f, 1f)
        val targetPageX = rx * p.width
        val targetPageY = ry * p.height
        val next = viewport.copy(
            panX = targetPageX * viewport.scale - width / 2f,
            panY = targetPageY * viewport.scale - height / 2f,
        ).clamped()
        gesturing = true
        EinkRefresher.enterFastInteractiveMode(this)
        applyViewport(next, notify = false)
    }

    private fun Mode.isSelection() = this == Mode.SEL_MOVE || this == Mode.SEL_SCALE || this == Mode.SEL_ROTATE

    private fun startGesture(e: MotionEvent) {
        downTime = e.eventTime
        downX = e.getX(0); downY = e.getY(0)
        lastX = downX; lastY = downY
        travel = 0f
        panStarted = false
        maxPointers = e.pointerCount
        val r = ruler
        mode = when {
            viewport.isZoomed && minimapRect.contains(downX, downY) -> {
                panToMinimapPoint(downX, downY)
                Mode.MINIMAP
            }
            r != null && r.contains(viewport.toPageX(downX), viewport.toPageY(downY)) -> Mode.RULER
            else -> Mode.PAN
        }
    }

    private fun finishGesture(e: MotionEvent) {
        val duration = e.eventTime - downTime
        val tapSlop = 12f * density
        if (maxPointers >= 2) {
            val fingersClose = pinchStartDist <= MAX_MULTI_TAP_DIST_DP * density
            if (fingersClose && !penActivelyWriting() &&
                duration < MULTI_TAP_MS && travel < 36f * density &&
                (mode == Mode.PAN || mode == Mode.PINCH || mode == Mode.NONE)
            ) {
                pinchStartVp?.let { applyViewport(it, notify = false) }
                listener?.onMultiFingerTap(maxPointers)
            }
        } else if (mode == Mode.PAN) {
            val dx = e.x - downX
            val dy = e.y - downY
            if (!viewport.isZoomed && abs(dx) > SWIPE_MIN_DP * density && abs(dx) > abs(dy) * 1.5f) {
                listener?.onSwipe(if (dx < 0) 1 else -1)
            } else if (abs(dx) < tapSlop && abs(dy) < tapSlop && duration < TAP_MS) {
                if (e.eventTime - lastTapTime < DOUBLE_TAP_MS && viewport.isZoomed) {
                    applyViewport(viewport.reset(), notify = true)
                    lastTapTime = 0L
                } else {
                    listener?.onTap(viewport.toPageX(e.x), viewport.toPageY(e.y))
                    lastTapTime = e.eventTime
                }
            }
        }
        if (mode == Mode.RULER || mode == Mode.RULER_ROTATE) {
            EinkRefresher.exitFastInteractiveMode(this)
            ruler?.let { listener?.onRulerMoved(it) }
        }
        endViewportGesture()
    }

    private fun rejectGesture() {
        rejected = true
        endViewportGesture()
        mode = Mode.NONE
    }

    private fun endViewportGesture() {
        pinchStartVp = null
        EinkRefresher.exitFastInteractiveMode(this)
        if (gesturing) {
            gesturing = false
            listener?.onViewportChanged(viewport)
            invalidate()
        }
    }

    private fun handleSelection(e: MotionEvent): Boolean {
        val px = viewport.toPageX(e.x); val py = viewport.toPageY(e.y)
        val base = selectionPage ?: return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val b = SelectionOps.bounds(base, selection) ?: return true
                val scale = viewport.scale
                val pad = 8f * density / scale
                val hit = HANDLE_DP * density / scale
                val cx = (b[0] + b[2]) / 2f
                val rotY = b[1] - pad - ROTATE_OFFSET_DP * density / scale
                selStartX = px; selStartY = py
                mode = when {
                    hypot(px - cx, py - rotY) < hit -> {
                        selPivotX = cx; selPivotY = (b[1] + b[3]) / 2f
                        Mode.SEL_ROTATE
                    }
                    hypot(px - (b[2] + pad), py - (b[3] + pad)) < hit -> {
                        selPivotX = b[0]; selPivotY = b[1]
                        Mode.SEL_SCALE
                    }
                    px in b[0] - pad..b[2] + pad && py in b[1] - pad..b[3] + pad -> Mode.SEL_MOVE
                    else -> {
                        listener?.onSelectionDismissed()
                        Mode.NONE
                    }
                }
                if (mode.isSelection()) {
                    EinkRefresher.enterFastInteractiveMode(this)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val t = selectionTransform(px, py) ?: return true
                previewTransform = t
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                EinkRefresher.exitFastInteractiveMode(this)
                val t = selectionTransform(px, py)
                val moved = hypot(px - selStartX, py - selStartY) > 2f / viewport.scale
                previewTransform = null
                if (t != null && moved) {
                    listener?.onSelectionTransformed(t)
                } else {
                    invalidate()
                }
                mode = Mode.NONE
            }
            MotionEvent.ACTION_CANCEL -> {
                EinkRefresher.exitFastInteractiveMode(this)
                previewTransform = null
                mode = Mode.NONE
                invalidate()
            }
        }
        return true
    }

    private fun selectionTransform(px: Float, py: Float): Affine? = when (mode) {
        Mode.SEL_MOVE -> Affine.translate(px - selStartX, py - selStartY)
        Mode.SEL_SCALE -> {
            val d0 = hypot(selStartX - selPivotX, selStartY - selPivotY)
            val d1 = hypot(px - selPivotX, py - selPivotY)
            if (d0 < 1f) null else Affine.scale((d1 / d0).coerceIn(0.1f, 10f), selPivotX, selPivotY)
        }
        Mode.SEL_ROTATE -> {
            val a0 = atan2(selStartY - selPivotY, selStartX - selPivotX)
            val a1 = atan2(py - selPivotY, px - selPivotX)
            Affine.rotate(a1 - a0, selPivotX, selPivotY)
        }
        else -> null
    }

    private fun distance(e: MotionEvent) = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    private fun angle(e: MotionEvent) = atan2(e.getY(1) - e.getY(0), e.getX(1) - e.getX(0))
    private fun focusX(e: MotionEvent): Float = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
    private fun focusY(e: MotionEvent): Float = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()

    // endregion

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cache?.recycle()
        cache = null
        cacheCanvas = null
        cacheDirty = true
    }

    companion object {
        private const val TOOL_TYPE_PALM = 5
        private const val SWIPE_MIN_DP = 72f
        private const val PALM_DP = 22f
        private const val PALM_POST_PEN_MS = 180L
        private const val MAX_MULTI_TAP_DIST_DP = 96f
        private const val TAP_MS = 300L
        private const val DOUBLE_TAP_MS = 350L
        private const val MULTI_TAP_MS = 360L
        private const val HANDLE_DP = 24f
        private const val ROTATE_OFFSET_DP = 28f
        private val OUTSIDE_COLOR_LCD = Color.parseColor("#F4F4F5")
    }
}
