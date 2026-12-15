package com.adnote.pen

import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import kotlin.math.max
import kotlin.math.min

/**
 * 墨水屏硬件波形分级刷新调度器（基于文石 EpdController 真实签名实现，非文石墨水屏与彩屏自适应降级）。
 *
 * 物理波形四级纪律：
 * 1. [refreshUiControl]：纯黑白控件切换，使用 DU 二值波形（~50ms 瞬时翻转，零灰阶残影，不牵连画布）；
 * 2. [refreshHandwritingPenUp] / [refreshRegion]：笔画落盘、局部擦除、单步撤销，仅刷新脏矩形区域
 *    （优先 HAND_WRITING_REPAINT_MODE / GU_FAST / GU）；
 * 3. [enterFastInteractiveMode] / [exitFastInteractiveMode]：平移、缩放、直尺拖拽、选区线框变换期间，
 *    挂载 DU / ANIMATION_X 瞬态极速波形，松手后恢复并补一次局部灰阶清残影；
 * 4. [fullRefresh]：GC16 全屏深刷，仅在翻页达到阈值或用户主动点击「全刷」时执行。
 */
object EinkRefresher {

    private var pageTurns = 0
    private var fastModeActive = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val isEinkScreen: Boolean by lazy {
        DeviceDetector.detect().screenCategory == ScreenCategory.EINK
    }

    /**
     * GC16 全屏刷新以彻底消除微胶囊残影。
     */
    fun fullRefresh(view: View) {
        pageTurns = 0
        val onyxSuccess = runCatching {
            EpdController.refreshScreen(view, UpdateMode.GC)
            true
        }.getOrDefault(false)

        if (onyxSuccess) return

        if (isEinkScreen) {
            flashUniversalEink(view)
        } else {
            view.invalidate()
        }
    }

    /**
     * 翻页刷新：平时用无闪烁灰阶局部波形（REGAL / GU），每翻 [fullEvery] 页做一次 GC16 全刷。
     */
    fun onPageTurned(view: View, fullEvery: Int) {
        pageTurns++
        if (fullEvery > 0 && pageTurns >= fullEvery) {
            if (isEinkScreen) fullRefresh(view) else pageTurns = 0
            return
        }
        refreshCanvasPartial(view)
    }

    /**
     * 提笔合成专用局部刷新：仅刷新本笔脏矩形区域，使用文石手写重绘专属波形。
     */
    fun refreshHandwritingPenUp(view: View, dirty: Rect?) {
        val mode = modeNamed("HAND_WRITING_REPAINT_MODE")
            ?: modeNamed("GU_FAST")
            ?: modeNamed("GU")
            ?: return
        if (dirty != null && !dirty.isEmpty && view.width > 0 && view.height > 0) {
            val l = max(0, dirty.left - 4)
            val t = max(0, dirty.top - 4)
            val r = min(view.width, dirty.right + 4)
            val b = min(view.height, dirty.bottom + 4)
            if (l < r && t < b) {
                val ok = runCatching {
                    EpdController.refreshScreenRegion(view, l, t, r, b, mode)
                    true
                }.recoverCatching {
                    EpdController.invalidate(view, l, t, r, b, mode)
                    true
                }.getOrDefault(false)
                if (ok) return
            }
        }
        runCatching { EpdController.refreshScreen(view, mode) }
    }

    /**
     * 画布指定脏矩形的 16 级灰阶局部刷新（擦除、单步撤销/重做、几何规整后使用）。
     */
    fun refreshRegion(view: View, dirty: Rect?) {
        if (dirty == null || dirty.isEmpty || view.width <= 0 || view.height <= 0) {
            refreshCanvasPartial(view)
            return
        }
        val l = max(0, dirty.left - 6)
        val t = max(0, dirty.top - 6)
        val r = min(view.width, dirty.right + 6)
        val b = min(view.height, dirty.bottom + 6)
        if (l >= r || t >= b) {
            refreshCanvasPartial(view)
            return
        }
        val mode = preferredGrayMode() ?: return
        val ok = runCatching {
            EpdController.refreshScreenRegion(view, l, t, r, b, mode)
            true
        }.recoverCatching {
            EpdController.invalidate(view, l, t, r, b, mode)
            true
        }.getOrDefault(false)
        if (!ok) {
            refreshCanvasPartial(view)
        }
    }

    /**
     * 整块画布的无闪 16 级灰阶刷新（弹窗关闭、整页替换、缩放档位切换后使用）。
     */
    fun refreshFast(view: View) {
        refreshCanvasPartial(view)
    }

    fun refreshCanvasPartial(view: View) {
        val mode = preferredGrayMode() ?: return
        runCatching { EpdController.refreshScreen(view, mode) }
    }

    /**
     * 纯黑白 UI 控件极速微刷（优先 DU 二值波形，~50ms 响应）：仅刷新单个按钮、胶囊或工具栏。
     */
    fun refreshUiControl(view: View) {
        val mode = modeNamed("DU") ?: modeNamed("GU_FAST") ?: modeNamed("GU") ?: return
        runCatching {
            EpdController.invalidate(view, mode)
        }.onFailure {
            runCatching { EpdController.refreshScreen(view, mode) }
        }
    }

    /**
     * 进入连续拖拽/缩放极速交互模式（DU / ANIMATION_X）：
     * 抑制双指平移缩放、直尺拖动、套索线框变换期间的多帧灰阶拖尾残影。
     */
    fun enterFastInteractiveMode(view: View) {
        if (fastModeActive) return
        fastModeActive = true
        val fastMode = modeNamed("DU") ?: modeNamed("ANIMATION_X") ?: modeNamed("GU_FAST") ?: return
        runCatching { EpdController.setViewDefaultUpdateMode(view, fastMode) }
        runCatching { EpdController.applyTransientUpdate(fastMode) }
    }

    /**
     * 退出连续交互极速模式，恢复默认波形并补一次无闪灰阶刷新固化清晰线条。
     */
    fun exitFastInteractiveMode(view: View) {
        if (!fastModeActive) return
        fastModeActive = false
        runCatching { EpdController.clearTransientUpdate(false) }
        runCatching { EpdController.resetViewUpdateMode(view) }
        refreshCanvasPartial(view)
    }

    private fun preferredGrayMode(): UpdateMode? {
        val regalSupported = runCatching { EpdController.supportRegal() }.getOrDefault(false)
        if (regalSupported) {
            modeNamed("REGAL")?.let { return it }
        }
        return modeNamed("GU") ?: modeNamed("REGAL") ?: modeNamed("DU")
    }

    private fun modeNamed(name: String): UpdateMode? =
        runCatching { UpdateMode.valueOf(name) }
            .recoverCatching { UpdateMode.getTypeByName(name) }
            .getOrNull()

    /**
     * 非文石墨水屏（掌阅、汉王等无公开 SDK 机型）温和单脉冲清残影。
     */
    private fun flashUniversalEink(view: View) {
        val root = view.rootView as? ViewGroup ?: run {
            view.invalidate()
            return
        }
        val overlay = View(view.context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.BLACK)
        }
        root.addView(overlay)
        mainHandler.postDelayed({
            runCatching { root.removeView(overlay) }
            view.invalidate()
        }, 95L)
    }
}
