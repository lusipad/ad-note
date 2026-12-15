package com.adnote.pen

import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import com.adnote.ink.RawStrokeCollector
import com.adnote.model.InkPoint
import com.adnote.model.PenType
import com.adnote.model.StylusButtonAction
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import kotlin.math.hypot
import kotlin.math.pow

/**
 * 文石 (Onyx BOOX) / 得到阅读器 Max 硬件直绘低延迟通道（2.0 重构版）。
 *
 * 关键修复与优化：
 * 1. 保持底层采样常开：日常落笔与画布刷新仅通过 [setRenderEnabled] 与 [onPenUpRefresh] 协同，
 *    不再频繁调用 `setRawDrawingEnabled(false)` 关停输入读取器，彻底根治快速连写「吞笔/断触」；
 * 2. 绕过文石 SDK `RawInputReader.setExcludeRect(emptyList())` 直接 return 不清空的字节码缺陷：
 *    当排除区列表为空时，传入 `1×1` 边角哑元矩形覆盖 JNI 排除区，并调用 `EpdController.setScreenHandWritingRegionExclude` 清空；
 * 3. 关闭无意义的 40ms 书写轮询拷贝，仅在开启「停顿几何规整」时按需启用；
 * 4. 启用文石原生侧键/笔尾橡皮直绘通道 `setEraserRawDrawingEnabled` 与固件手写排除手指触控 `enableFingerTouch(false)`。
 */
class OnyxPenInput : PenInput {

    override val name: String = "文石硬件直绘通道 (TouchHelper)"
    override val isHardwareBypass: Boolean = true

    private var touchHelper: TouchHelper? = null
    private var listener: PenInputListener? = null
    private var attachedView: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var moveCallbackEnabled: Boolean = false
    private var moveDispatchPending = false

    /** 设备压感最大值：不同型号为 4096 或 8192，优先向固件查询。 */
    private val maxPressure: Float by lazy {
        runCatching {
            val epd = EpdController::class.java
            (epd.getMethod("getMaxTouchPressure").invoke(null) as Number).toFloat()
        }.recoverCatching {
            EpdController.MAX_TOUCH_PRESSURE
        }.getOrNull()?.takeIf { it > 0f } ?: 4096f
    }

    private val strokeCollector = RawStrokeCollector()
    private val eraseCollector = RawStrokeCollector()

    private val dispatchMoveRunnable = Runnable {
        moveDispatchPending = false
        if (!moveCallbackEnabled) return@Runnable
        val pts = strokeCollector.snapshot()
        if (pts.isNotEmpty()) {
            listener?.onDrawing(pts)
        }
    }

    override fun attach(view: View, limitRect: Rect, listener: PenInputListener) {
        this.listener = listener
        this.attachedView = view

        val callback = object : RawInputCallback() {
            override fun onBeginRawDrawing(b: Boolean, touchPoint: TouchPoint) {
                strokeCollector.begin(touchPoint.toInkPoint())
                mainHandler.removeCallbacks(dispatchMoveRunnable)
                moveDispatchPending = false
                mainHandler.post { this@OnyxPenInput.listener?.onPenDown() }
            }

            override fun onEndRawDrawing(b: Boolean, touchPoint: TouchPoint) {
                mainHandler.removeCallbacks(dispatchMoveRunnable)
                moveDispatchPending = false
                val points = strokeCollector.end(touchPoint.toInkPoint())
                mainHandler.post {
                    if (points.isEmpty()) this@OnyxPenInput.listener?.onDrawing(emptyList())
                    else this@OnyxPenInput.listener?.onStroke(points)
                }
            }

            override fun onRawDrawingTouchPointMoveReceived(touchPoint: TouchPoint) {
                strokeCollector.move(touchPoint.toInkPoint())
                if (moveCallbackEnabled && !moveDispatchPending) {
                    moveDispatchPending = true
                    mainHandler.postDelayed(dispatchMoveRunnable, 45L)
                }
            }

            override fun onRawDrawingTouchPointListReceived(touchPointList: TouchPointList) {
                val pts = touchPointList.points ?: return
                strokeCollector.list(pts.map { it.toInkPoint() })
            }

            override fun onBeginRawErasing(b: Boolean, touchPoint: TouchPoint) {
                eraseCollector.begin(touchPoint.toInkPoint())
                mainHandler.post { this@OnyxPenInput.listener?.onPenDown() }
            }

            override fun onEndRawErasing(b: Boolean, touchPoint: TouchPoint) {
                val points = eraseCollector.end(touchPoint.toInkPoint())
                mainHandler.post {
                    if (points.isEmpty()) this@OnyxPenInput.listener?.onErasing(emptyList())
                    else this@OnyxPenInput.listener?.onErase(points)
                }
            }

            override fun onRawErasingTouchPointMoveReceived(touchPoint: TouchPoint) {
                eraseCollector.move(touchPoint.toInkPoint())
            }

            override fun onRawErasingTouchPointListReceived(touchPointList: TouchPointList) {
                val pts = touchPointList.points ?: return
                eraseCollector.list(pts.map { it.toInkPoint() })
            }

            override fun onPenUpRefresh(refreshRect: RectF?) {
                val rectCopy = refreshRect?.let { RectF(it) }
                mainHandler.post {
                    this@OnyxPenInput.listener?.onHardwarePenUpRefresh(rectCopy)
                }
            }
        }

        try {
            touchHelper = TouchHelper.create(view, callback).apply {
                setStrokeStyle(TouchHelper.STROKE_STYLE_FOUNTAIN)
                setStrokeColor(Color.BLACK)
                setLimitRect(limitRect, CLEAR_EXCLUDE_SENTINEL)
                // 严禁手指触发固件画线，手指事件透传给 Android View 做翻页/双指手势
                runCatching { enableFingerTouch(false) }
                // 启用停笔自动合并通知：连写间隔 <160ms 不打断，停笔达 160ms 回调局部刷新固化矢量笔迹
                runCatching {
                    @Suppress("DEPRECATION")
                    setPenUpRefreshEnabled(true)
                    setPenUpRefreshTimeMs(160)
                }
                openRawDrawing()
                enableSideBtnErase(true)
                runCatching { setEraserRawDrawingEnabled(true, TouchHelper.STROKE_STYLE_PENCIL) }
            }
            Log.i(TAG, "TouchHelper 已挂载: limitRect=$limitRect, maxPressure=$maxPressure")
        } catch (t: Throwable) {
            Log.e(TAG, "TouchHelper 初始化失败", t)
            throw t
        }
    }

    override fun setEnabled(enabled: Boolean) {
        runCatching { touchHelper?.setRawDrawingEnabled(enabled) }
    }

    override fun setStrokeWidth(width: Float) {
        runCatching { touchHelper?.setStrokeWidth(width.coerceAtLeast(1f)) }
    }

    override fun setStrokeColor(color: Int) {
        runCatching { touchHelper?.setStrokeColor(color) }
    }

    override fun setPenStyle(pen: PenType) {
        val helper = touchHelper ?: return
        val style = when (pen) {
            PenType.FOUNTAIN -> TouchHelper.STROKE_STYLE_FOUNTAIN
            PenType.BRUSH -> TouchHelper.STROKE_STYLE_NEO_BRUSH
            PenType.MARKER, PenType.HIGHLIGHTER -> TouchHelper.STROKE_STYLE_MARKER
            PenType.PENCIL -> TouchHelper.STROKE_STYLE_CHARCOAL
            PenType.BALLPOINT -> TouchHelper.STROKE_STYLE_PENCIL
        }
        runCatching { helper.setStrokeStyle(style) }
            .onFailure { runCatching { helper.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL) } }
    }

    override fun setDashStyle() {
        val helper = touchHelper ?: return
        runCatching { helper.setStrokeStyle(TouchHelper.STROKE_STYLE_DASH) }
            .onFailure { runCatching { helper.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL) } }
    }

    override fun setEraserTrailStyle() {
        runCatching { touchHelper?.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL) }
    }

    override fun setRenderEnabled(enabled: Boolean) {
        val helper = touchHelper ?: return
        runCatching { helper.setRawDrawingRenderEnabled(enabled) }
            .onFailure { Log.w(TAG, "setRawDrawingRenderEnabled 不可用: ${it.message}") }
    }

    override fun setMoveCallbackEnabled(enabled: Boolean) {
        moveCallbackEnabled = enabled
        if (!enabled) {
            mainHandler.removeCallbacks(dispatchMoveRunnable)
            moveDispatchPending = false
        }
    }

    override fun updateRegion(limitRect: Rect, excludeRects: List<Rect>) {
        val helper = touchHelper ?: return
        val view = attachedView
        if (excludeRects.isEmpty()) {
            // 关键修复：文石 RawInputReader.setExcludeRect 对空列表直接 return 不清空 JNI 死区，
            // 必须传入 1x1 边角哑元覆盖底层数组，并同步清空 EpdController 区域排除表
            runCatching { helper.setLimitRect(limitRect, CLEAR_EXCLUDE_SENTINEL) }
            if (view != null) {
                runCatching { EpdController.setScreenHandWritingRegionExclude(view, emptyArray()) }
            }
        } else {
            runCatching { helper.setLimitRect(limitRect, excludeRects) }
        }
    }

    override fun setLimitRect(rect: Rect) {
        runCatching { touchHelper?.setLimitRect(listOf(rect)) }
    }

    override fun setExcludeRects(rects: List<Rect>) {
        val helper = touchHelper ?: return
        val view = attachedView
        if (rects.isEmpty()) {
            runCatching { helper.setExcludeRect(CLEAR_EXCLUDE_SENTINEL) }
            if (view != null) {
                runCatching { EpdController.setScreenHandWritingRegionExclude(view, emptyArray()) }
            }
        } else {
            runCatching { helper.setExcludeRect(rects) }
        }
    }

    override fun setStylusButtonAction(action: StylusButtonAction) {
        runCatching { touchHelper?.enableSideBtnErase(action == StylusButtonAction.ERASER) }
    }

    override fun detach() {
        mainHandler.removeCallbacks(dispatchMoveRunnable)
        moveDispatchPending = false
        runCatching { touchHelper?.closeRawDrawing() }
        attachedView = null
        touchHelper = null
        listener = null
    }

    private fun TouchPoint.toInkPoint(): InkPoint {
        val rawP = (this.pressure / maxPressure).coerceIn(0f, 1f)
        // 电磁笔轻压区间非线性伽马校准（p^0.82），使日常轻快书写出墨饱满不断线，重压仍有清晰顿笔
        val calibratedP = if (rawP <= 0f) 0.5f else rawP.pow(0.82f).coerceIn(0.05f, 1f)
        val tiltRad = if (this.tiltX != 0 || this.tiltY != 0) {
            (hypot(this.tiltX.toFloat(), this.tiltY.toFloat()) / 90f * (Math.PI.toFloat() / 2f))
                .coerceIn(0f, Math.PI.toFloat() / 2f)
        } else {
            0f
        }
        return InkPoint(
            x = this.x,
            y = this.y,
            pressure = calibratedP,
            t = if (this.timestamp > 0) this.timestamp else System.currentTimeMillis(),
            tilt = tiltRad,
        )
    }

    companion object {
        private const val TAG = "OnyxPenInput"
        /** 用于覆盖文石 JNI 层非空排除区检查的 1×1 左上角哑元像素 */
        private val CLEAR_EXCLUDE_SENTINEL = listOf(Rect(0, 0, 1, 1))
    }
}
