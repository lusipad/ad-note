package com.adnote.pen

import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.adnote.model.InkPoint
import com.adnote.model.PenType
import com.adnote.model.StylusButtonAction

/** 画笔通道回调。坐标均为画布视图局部坐标，由调用方换算为页面坐标。 */
interface PenInputListener {
    /** 笔画书写完成（提笔） */
    fun onStroke(points: List<InkPoint>)

    /** 橡皮擦除轨迹完成 */
    fun onErase(points: List<InkPoint>)

    /** 笔迹移动中实时预览（通用触控通道或开启停顿几何规整时回调）；空列表表示本笔被取消 */
    fun onDrawing(points: List<InkPoint>) {}

    /** 橡皮（笔尾/侧键）移动中的实时轨迹 */
    fun onErasing(points: List<InkPoint>) {}

    /** 按住笔身按键书写（按键被设置为套索、荧光笔时） */
    fun onAltDrawing(points: List<InkPoint>) {}

    fun onAltStroke(points: List<InkPoint>) {}

    /** 笔尖（或笔尾橡皮）实际接触屏幕，一次书写开始。用于精准屏蔽同时搭在屏幕上的手掌。 */
    fun onPenDown() {}

    /** 笔尖悬停在屏幕上方（仅彩屏用于绘制光标，不封锁手指翻页手势） */
    fun onHover(x: Float, y: Float, eraser: Boolean) {}

    fun onHoverExit() {}

    /** 文石硬件直绘停笔达到设定间隔后请求把最新矢量内容刷入 EPD 屏幕 */
    fun onHardwarePenUpRefresh(refreshRect: RectF?) {}
}

interface PenInput {
    val name: String

    /** 是否为具备底层 EPD 旁路直写能力的硬件通道（如文石 TouchHelper）。 */
    val isHardwareBypass: Boolean get() = false

    fun attach(view: View, limitRect: Rect, listener: PenInputListener)

    /** 彻底开关画笔输入（仅在打开对话框/弹出菜单或窗口失焦时置 false）。 */
    fun setEnabled(enabled: Boolean)

    fun setStrokeWidth(width: Float)

    fun setStrokeColor(color: Int) {}

    /** 切换硬件直绘的笔型（文石固件支持钢笔、马克笔、毛笔、炭铅等笔锋）。 */
    fun setPenStyle(pen: PenType) {}

    /** 直绘层改用虚线（套索轨迹、在底纹/底图上擦除时的路径提示）。 */
    fun setDashStyle() {}

    /** 直绘层改用普通实线，用于纯白空白页上的橡皮擦除轨迹。 */
    fun setEraserTrailStyle() {}

    /**
     * 是否由硬件直绘层实时向 EPD 写入像素。
     * 注意：置为 false 时仍保持底层触控采样开启（不丢笔），仅允许 Android 视图帧刷新到屏幕。
     */
    fun setRenderEnabled(enabled: Boolean) {}

    /**
     * 是否需要在书写移动过程中向主线程派发 [PenInputListener.onDrawing]（文石通道仅在开启停顿几何规整时启用）。
     */
    fun setMoveCallbackEnabled(enabled: Boolean) {}

    /**
     * 原子更新可书写区域与浮动面板排除区域（均为相对画布视图的局部坐标）。
     */
    fun updateRegion(limitRect: Rect, excludeRects: List<Rect>) {
        setLimitRect(limitRect)
        setExcludeRects(excludeRects)
    }

    fun setLimitRect(rect: Rect) {}

    fun setExcludeRects(rects: List<Rect>) {}

    /**
     * 手指同时按下多指或单指命中交互控件时，把事件转交给画布处理缩放、翻页与多指点按。
     */
    fun setGestureDelegate(delegate: ((MotionEvent) -> Boolean)?, interceptFinger: (MotionEvent) -> Boolean = { false }) {}

    fun setStylusButtonAction(action: StylusButtonAction) {}

    /** 是否在预览笔迹末端追加系统预测的点（降低通用触控通道视觉延迟）。 */
    fun setPredictionEnabled(enabled: Boolean) {}

    fun detach()
}
