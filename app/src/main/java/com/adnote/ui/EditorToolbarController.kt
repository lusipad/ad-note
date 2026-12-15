package com.adnote.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import com.adnote.R
import com.adnote.model.DockPosition
import com.adnote.model.Tool
import com.adnote.model.ToolState
import com.adnote.pen.EinkRefresher

/**
 * 编辑器极简无框工具栏控制器：
 * - 统一管理单行 50dp 顶栏、左/右侧避手窄栏、底部可折叠页签条以及全屏沉浸胶囊；
 * - 搭载 3 槽位视觉化画笔库 [PenSlotView]、插入/收缩垂直空间工具与一键书签态；
 * - 未选中态纯透明无黑框，选中态纯黑实心底反白，采用 DU 二值微刷（~50ms）局部更新控件，绝不引起画布闪动。
 */
class EditorToolbarController(
    private val activity: EditorActivity,
    private val onRegionMaybeChanged: () -> Unit,
) {
    val toolbar: View = activity.findViewById(R.id.toolbar)
    private val dividerTop: View = activity.findViewById(R.id.dividerTop)
    private val dockTop: ViewGroup = activity.findViewById(R.id.dockTop)
    private val dockLeft: ViewGroup = activity.findViewById(R.id.dockLeft)
    private val dockRight: ViewGroup = activity.findViewById(R.id.dockRight)
    private val dividerDockLeft: View = activity.findViewById(R.id.dividerDockLeft)
    private val dividerDockRight: View = activity.findViewById(R.id.dividerDockRight)
    private val layoutToolBarContent: LinearLayout = activity.findViewById(R.id.layoutToolBarContent)

    val slotPreset1: PenSlotView = activity.findViewById(R.id.slotPreset1)
    val slotPreset2: PenSlotView = activity.findViewById(R.id.slotPreset2)
    val slotPreset3: PenSlotView = activity.findViewById(R.id.slotPreset3)
    val btnToolPen: ImageButton = activity.findViewById(R.id.btnToolPen)
    val btnToolHighlighter: ImageButton = activity.findViewById(R.id.btnToolHighlighter)
    val btnToolEraser: ImageButton = activity.findViewById(R.id.btnToolEraser)
    val btnToolLasso: ImageButton = activity.findViewById(R.id.btnToolLasso)
    val btnToolSpace: ImageButton = activity.findViewById(R.id.btnToolSpace)
    val btnUndo: ImageButton = activity.findViewById(R.id.btnUndo)
    val btnRedo: ImageButton = activity.findViewById(R.id.btnRedo)
    val btnBookmark: ImageButton = activity.findViewById(R.id.btnBookmark)
    val btnInNoteSearch: ImageButton = activity.findViewById(R.id.btnInNoteSearch)
    val layoutPageStrip: View = activity.findViewById(R.id.layoutPageStrip)
    val btnExitZen: View = activity.findViewById(R.id.btnExitZen)

    private val dividerPresets: View = activity.findViewById(R.id.dividerPresets)
    private val dividerUndo: View = activity.findViewById(R.id.dividerUndo)

    var isZenMode: Boolean = false
        private set

    var isPageStripVisible: Boolean = false
        private set

    private val presetSlots: List<PenSlotView> = listOf(slotPreset1, slotPreset2, slotPreset3)

    private val toolButtons: Map<Tool, ImageButton> = mapOf(
        Tool.PEN to btnToolPen,
        Tool.HIGHLIGHTER to btnToolHighlighter,
        Tool.ERASER to btnToolEraser,
        Tool.LASSO to btnToolLasso,
        Tool.SPACE to btnToolSpace,
    )

    fun renderState(tools: ToolState) {
        val activePreset = tools.activePresetIndex()
        val presets = tools.presets
        presetSlots.forEachIndexed { idx, slot ->
            val preset = presets.getOrNull(idx)
            if (preset != null) {
                slot.visibility = View.VISIBLE
                slot.bind(preset, activePreset == idx)
            } else {
                slot.visibility = View.GONE
            }
        }

        toolButtons.forEach { (tool, btn) ->
            // 当处于 3 个快捷槽位对应的 PEN/HIGHLIGHTER 时，只高亮槽位或主图标之一，避免视觉双重黑块；
            // 若当前笔参数不属于前三个槽位（例如单独调过或处于 SHAPE 模式），高亮对应工具图标
            val active = when (tool) {
                Tool.PEN -> (tools.tool == Tool.PEN && (activePreset == null || activePreset >= 3)) || tools.tool == Tool.SHAPE
                Tool.HIGHLIGHTER -> tools.tool == Tool.HIGHLIGHTER && (activePreset == null || activePreset >= 3)
                else -> tools.tool == tool
            }
            setButtonActive(btn, active)
        }

        val activeContainer = when (tools.dockPosition) {
            DockPosition.TOP -> toolbar
            DockPosition.LEFT -> dockLeft
            DockPosition.RIGHT -> dockRight
        }
        if (!isZenMode) {
            EinkRefresher.refreshUiControl(activeContainer)
        }
    }

    fun updateUndoRedo(canUndo: Boolean, canRedo: Boolean) {
        val changed = btnUndo.isEnabled != canUndo || btnRedo.isEnabled != canRedo
        btnUndo.isEnabled = canUndo
        btnUndo.alpha = if (canUndo) 1f else 0.3f
        btnRedo.isEnabled = canRedo
        btnRedo.alpha = if (canRedo) 1f else 0.3f
        if (changed && !isZenMode) {
            EinkRefresher.refreshUiControl(btnUndo)
            EinkRefresher.refreshUiControl(btnRedo)
        }
    }

    fun setPageStripVisible(visible: Boolean) {
        isPageStripVisible = visible
        val shouldShow = visible && !isZenMode
        val targetVis = if (shouldShow) View.VISIBLE else View.GONE
        if (layoutPageStrip.visibility == targetVis) return
        layoutPageStrip.visibility = targetVis
        onRegionMaybeChanged()
        if (shouldShow) {
            EinkRefresher.refreshUiControl(layoutPageStrip)
        }
    }

    fun updateBookmarkState(bookmarked: Boolean) {
        btnBookmark.setImageResource(
            if (bookmarked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark
        )
        btnBookmark.contentDescription = if (bookmarked) "取消本页书签" else "添加本页书签"
        if (!isZenMode) {
            EinkRefresher.refreshUiControl(btnBookmark)
        }
    }

    private fun setButtonActive(btn: ImageButton, active: Boolean) {
        btn.setBackgroundResource(if (active) R.drawable.bg_tool_active else R.drawable.bg_tool_idle)
        btn.imageTintList = if (active) ColorStateList.valueOf(Color.WHITE) else null
    }

    fun applyDockPosition(dock: DockPosition) {
        if (isZenMode) return
        val vertical = dock == DockPosition.LEFT || dock == DockPosition.RIGHT
        (layoutToolBarContent.parent as? ViewGroup)?.removeView(layoutToolBarContent)
        configureOrientation(vertical)

        when (dock) {
            DockPosition.TOP -> {
                dockTop.addView(layoutToolBarContent)
                dockTop.visibility = View.VISIBLE
                dockLeft.visibility = View.GONE
                dividerDockLeft.visibility = View.GONE
                dockRight.visibility = View.GONE
                dividerDockRight.visibility = View.GONE
            }
            DockPosition.LEFT -> {
                dockLeft.addView(layoutToolBarContent)
                dockLeft.visibility = View.VISIBLE
                dividerDockLeft.visibility = View.VISIBLE
                dockTop.visibility = View.GONE
                dockRight.visibility = View.GONE
                dividerDockRight.visibility = View.GONE
            }
            DockPosition.RIGHT -> {
                dockRight.addView(layoutToolBarContent)
                dockRight.visibility = View.VISIBLE
                dividerDockRight.visibility = View.VISIBLE
                dockTop.visibility = View.GONE
                dockLeft.visibility = View.GONE
                dividerDockLeft.visibility = View.GONE
            }
        }
        onRegionMaybeChanged()
    }

    private fun configureOrientation(vertical: Boolean) {
        val d = activity.resources.displayMetrics.density
        layoutToolBarContent.orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        layoutToolBarContent.gravity = Gravity.CENTER
        val padH = if (vertical) (4 * d).toInt() else (2 * d).toInt()
        val padV = if (vertical) (8 * d).toInt() else 0
        layoutToolBarContent.setPadding(padH, padV, padH, padV)

        val divThick = (1 * d).toInt().coerceAtLeast(1)
        val divSpan = (22 * d).toInt()
        val divMargin = (5 * d).toInt()
        listOf(dividerPresets, dividerUndo).forEach { div ->
            div.layoutParams = if (vertical) {
                LinearLayout.LayoutParams(divSpan, divThick).apply { setMargins(0, divMargin, 0, divMargin) }
            } else {
                LinearLayout.LayoutParams(divThick, divSpan).apply { setMargins(divMargin, 0, divMargin, 0) }
            }
        }

        val slotW = (44 * d).toInt()
        val slotH = (38 * d).toInt()
        val gap = (2 * d).toInt()
        presetSlots.forEach { slot ->
            slot.layoutParams = if (vertical) {
                LinearLayout.LayoutParams(slotW, slotH).apply { setMargins(0, 0, 0, gap) }
            } else {
                LinearLayout.LayoutParams(slotW, slotH).apply { setMargins(0, 0, gap, 0) }
            }
        }

        val btnW = if (vertical) (42 * d).toInt() else (38 * d).toInt()
        val btnH = (38 * d).toInt()
        (toolButtons.values + listOf(btnUndo, btnRedo)).forEach { btn ->
            btn.layoutParams = if (vertical) {
                LinearLayout.LayoutParams(btnW, btnH).apply { setMargins(0, 0, 0, gap) }
            } else {
                LinearLayout.LayoutParams(btnW, btnH).apply { setMargins(0, 0, gap, 0) }
            }
        }
    }

    fun enterZenMode() {
        if (isZenMode) return
        isZenMode = true
        toolbar.visibility = View.GONE
        dividerTop.visibility = View.GONE
        dockLeft.visibility = View.GONE
        dividerDockLeft.visibility = View.GONE
        dockRight.visibility = View.GONE
        dividerDockRight.visibility = View.GONE
        layoutPageStrip.visibility = View.GONE
        btnExitZen.visibility = View.VISIBLE
        onRegionMaybeChanged()
    }

    fun exitZenMode(dock: DockPosition) {
        if (!isZenMode) return
        isZenMode = false
        toolbar.visibility = View.VISIBLE
        dividerTop.visibility = View.VISIBLE
        layoutPageStrip.visibility = if (isPageStripVisible) View.VISIBLE else View.GONE
        btnExitZen.visibility = View.GONE
        applyDockPosition(dock)
    }
}
