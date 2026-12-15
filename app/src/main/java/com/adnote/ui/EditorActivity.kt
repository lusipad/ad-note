package com.adnote.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adnote.R
import com.adnote.ink.Affine
import com.adnote.ink.EditHistory
import com.adnote.ink.Eraser
import com.adnote.ink.InkFilter
import com.adnote.ink.Ruler
import com.adnote.ink.ScratchOut
import com.adnote.ink.Selection
import com.adnote.ink.SelectionOps
import com.adnote.ink.ShapeRecognizer
import com.adnote.ink.StrokeGeometry
import com.adnote.ink.TextLayout
import com.adnote.ink.VerticalSpaceOp
import com.adnote.model.DockPosition
import com.adnote.model.EraserMode
import com.adnote.model.ImageItem
import com.adnote.model.InkPoint
import com.adnote.model.LegacyCoords
import com.adnote.model.Note
import com.adnote.model.NoteStamps
import com.adnote.model.Page
import com.adnote.model.PageOps
import com.adnote.model.PageTemplate
import com.adnote.model.PaperPresets
import com.adnote.model.PenPresets
import com.adnote.model.PenType
import com.adnote.model.Recording
import com.adnote.model.Stroke
import com.adnote.model.StylusButtonAction
import com.adnote.model.TextBox
import com.adnote.model.Tool
import com.adnote.model.ToolState
import com.adnote.model.Viewport
import com.adnote.pdf.PdfPageRenderer
import com.adnote.pen.DeviceDetector
import com.adnote.pen.EinkRefresher
import com.adnote.pen.PenInput
import com.adnote.pen.PenInputFactory
import com.adnote.pen.PenInputListener
import com.adnote.pen.ScreenCategory
import com.adnote.template.TemplateLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 墨水屏原生手写笔记编辑器（2.0 模块化零阻塞架构）。
 *
 * 职责聚焦：
 * - 画笔低延迟输入与 EPD 脏矩形局部刷新协调（不关停采样器、不锁死连写）；
 * - 页面切换、撤销重做、套索选区、自动落盘与后台离线识别；
 * - 工具栏与浮层对话框分别委托给 [EditorToolbarController] 与 [EditorDialogs]。
 */
class EditorActivity : AppCompatActivity() {

    private lateinit var note: Note
    private var currentPageIndex: Int = 0
    private var penInput: PenInput? = null
    private var pdfRenderer: PdfPageRenderer? = null
    private lateinit var assets: BitmapAssets

    private lateinit var barController: EditorToolbarController
    private lateinit var dialogs: EditorDialogs

    private lateinit var tvNoteTitle: TextView
    private lateinit var btnPrevPage: ImageButton
    private lateinit var tvPageIndicator: TextView
    private lateinit var btnNextPage: ImageButton
    private lateinit var inkCanvas: InkCanvasView
    private lateinit var tvStatusBanner: TextView
    private lateinit var layoutSelectionBar: View
    private lateinit var tvSelectionInfo: TextView
    private lateinit var layoutRecordingBar: View
    private lateinit var tvRecordingTime: TextView
    private lateinit var tvZoom: TextView
    private lateinit var rvPageStrip: RecyclerView
    private lateinit var pageStripAdapter: PageStripAdapter

    private val app get() = AdNoteApp.instance
    private val repo get() = AdNoteApp.instance.repository
    private val isEink by lazy { DeviceDetector.detect().screenCategory == ScreenCategory.EINK }

    private var tools: ToolState = ToolState()
    private val histories = HashMap<String, EditHistory<Page>>()
    private val activeLayers = HashMap<String, Int>()
    private var selection: Selection = Selection.EMPTY
    private var toolBeforeAutoLasso: Tool? = null
    private var spaceStartY: Float? = null

    // 停顿几何吸附状态
    private var shapeHoldJob: Runnable? = null
    private var holdSnappedResult: ShapeRecognizer.Result? = null
    private var holdBasePoints: List<InkPoint>? = null
    private var holdSnappedStroke: Stroke? = null
    private var lastPenMoveUptime: Long = 0L
    private var lastPenMovePoint: InkPoint? = null

    // 橡皮实时状态与预览
    private var eraseSnapshot: Page? = null
    private var erasedUpTo = 0
    private var eraserPreviewShown = false
    private var lastToolTapUptime = 0L

    // 文石硬件直绘停笔合并脏区累计（含旧版定制固件如得到 Max 不触发 onPenUpRefresh 时的 200ms 静默兜底）
    private var pendingPenUpDirtyRect: Rect? = null
    private var lastPenRegion: Pair<Rect, List<Rect>>? = null
    private val penUpFlushFallback = Runnable {
        if (!inkCanvas.isPenDown()) {
            flushPendingHardwarePenUp(null)
        }
    }

    private var resumed = false
    private var windowFocused = false
    private var overlayDepth = 0

    private val handler = Handler(Looper.getMainLooper())
    private val saveRunnable = Runnable { saveNow() }
    private val hideStatusRunnable = Runnable {
        tvStatusBanner.visibility = View.GONE
        updateExcludeRects()
        EinkRefresher.refreshRegion(inkCanvas, null)
    }
    private val hideEraserPreview = Runnable {
        eraserPreviewShown = false
        inkCanvas.hideEraserCursor()
    }

    private val player = AudioPlayer()
    private val recordTicker = object : Runnable {
        override fun run() {
            val active = RecordingSession.active ?: return
            val other = if (active.noteId != note.id) " (${active.noteTitle})" else ""
            tvRecordingTime.text = "录音中$other ${formatDuration(RecordingSession.elapsedMs)}"
            handler.postDelayed(this, if (isEink) 15_000L else 1_000L)
        }
    }

    private val recordingListener: (Recording) -> Unit = { rec ->
        note = note.copy(recordings = note.recordings + rec, updatedAt = System.currentTimeMillis())
        saveNow()
        updateRecordingBar()
    }

    private var pendingBackgroundAll = false

    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(::insertImage)
    }
    private val pickBackground = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(::applyCustomBackground)
    }
    private val requestMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording() else showStatus("未获得麦克风权限")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_editor)

        val noteId = intent.getStringExtra(EXTRA_NOTE_ID)
        val loaded = noteId?.let { repo.load(it) }
        if (loaded == null) {
            Toast.makeText(this, "未找到笔记", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        note = loaded
        tools = app.toolState.copy(tool = Tool.PEN)
        assets = BitmapAssets(repo.getNoteDir(note.id))
        RecordingSession.addListener(note.id, recordingListener)

        if (note.isPdf) {
            val pdfFile = repo.getPdfFile(note)
            if (pdfFile != null && pdfFile.exists()) pdfRenderer = PdfPageRenderer(pdfFile)
        }

        dialogs = EditorDialogs(this)
        barController = EditorToolbarController(this) { inkCanvas.post { updateExcludeRects() } }
        initViews()
        setupListeners()
        applyTools(refreshUi = false)
        barController.applyDockPosition(tools.dockPosition)
    }

    private fun initViews() {
        tvNoteTitle = findViewById(R.id.tvNoteTitle)
        btnPrevPage = findViewById(R.id.btnPrevPage)
        tvPageIndicator = findViewById(R.id.tvPageIndicator)
        btnNextPage = findViewById(R.id.btnNextPage)
        inkCanvas = findViewById(R.id.inkCanvas)
        tvStatusBanner = findViewById(R.id.tvStatusBanner)
        layoutSelectionBar = findViewById(R.id.layoutSelectionBar)
        tvSelectionInfo = findViewById(R.id.tvSelectionInfo)
        layoutRecordingBar = findViewById(R.id.layoutRecordingBar)
        tvRecordingTime = findViewById(R.id.tvRecordingTime)
        tvZoom = findViewById(R.id.tvZoom)
        rvPageStrip = findViewById(R.id.rvPageStrip)

        pageStripAdapter = PageStripAdapter(
            onSelectPage = { index -> goToPage(index) },
            onLongPressPage = { index ->
                if (PageOps.canEditStructure(note)) {
                    dialogs.showSinglePageActionsDialog(index) { refreshPageStrip() }
                } else {
                    dialogs.showEditBookmarkDialog(index)
                }
            },
        )
        rvPageStrip.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvPageStrip.itemAnimator = null
        rvPageStrip.adapter = pageStripAdapter
        if (!PageOps.canEditStructure(note)) {
            findViewById<View>(R.id.btnStripAddPage).visibility = View.GONE
        }

        inkCanvas.setAssets(assets)
        updateTitleView()
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btnBack).setOnClickListener {
            saveNow()
            finish()
        }
        tvNoteTitle.setOnClickListener { dialogs.showQuickNoteSwitcher() }
        tvNoteTitle.setOnLongClickListener { dialogs.showEditMetadataDialog(); true }
        barController.btnExitZen.setOnClickListener {
            barController.exitZenMode(tools.dockPosition)
        }

        // 3 个高频一键预设槽位：未激活时单击瞬间切笔；已激活时再点直接微调并写回该槽位；长按将当前笔存入槽位
        barController.slotPreset1.setOnClickListener { onPresetSlotTapped(0) }
        barController.slotPreset1.setOnLongClickListener { saveCurrentToPreset(0); true }
        barController.slotPreset2.setOnClickListener { onPresetSlotTapped(1) }
        barController.slotPreset2.setOnLongClickListener { saveCurrentToPreset(1); true }
        barController.slotPreset3.setOnClickListener { onPresetSlotTapped(2) }
        barController.slotPreset3.setOnLongClickListener { saveCurrentToPreset(2); true }

        barController.btnToolPen.setOnClickListener { onCoreToolTapped(Tool.PEN) }
        barController.btnToolPen.setOnLongClickListener { dialogs.showPenSettingsDialog(highlighter = false, target = Tool.PEN); true }

        barController.btnToolHighlighter.setOnClickListener { onCoreToolTapped(Tool.HIGHLIGHTER) }
        barController.btnToolHighlighter.setOnLongClickListener { dialogs.showPenSettingsDialog(highlighter = true, target = Tool.HIGHLIGHTER); true }

        barController.btnToolEraser.setOnClickListener { onCoreToolTapped(Tool.ERASER) }
        barController.btnToolEraser.setOnLongClickListener { dialogs.showEraserSettingsDialog(); true }

        barController.btnToolLasso.setOnClickListener { selectTool(Tool.LASSO) }
        barController.btnToolLasso.setOnLongClickListener { clipboardPaste(); true }

        barController.btnToolSpace.setOnClickListener {
            selectTool(Tool.SPACE)
            showStatus("上下拖动页面任意位置以插入或收缩垂直空间")
        }

        barController.btnUndo.setOnClickListener { undo() }
        barController.btnRedo.setOnClickListener { redo() }

        btnPrevPage.setOnClickListener { prevPage() }
        btnNextPage.setOnClickListener { nextPage(appendAtEnd = true) }
        tvPageIndicator.setOnClickListener { togglePageStrip() }
        tvPageIndicator.setOnLongClickListener { dialogs.showPageOverview(startWithOutline = false); true }

        barController.btnBookmark.setOnClickListener { toggleCurrentPageBookmark() }
        barController.btnBookmark.setOnLongClickListener { dialogs.showEditBookmarkDialog(currentPageIndex); true }
        barController.btnInNoteSearch.setOnClickListener { dialogs.showInNoteSearchDialog() }

        findViewById<View>(R.id.btnStripAddPage).setOnClickListener { insertPageAfterCurrent() }
        findViewById<View>(R.id.btnStripOverview).setOnClickListener { dialogs.showPageOverview(startWithOutline = false) }
        findViewById<View>(R.id.btnStripClose).setOnClickListener { setPageStripVisible(false) }

        findViewById<View>(R.id.btnRefresh).setOnClickListener {
            flushCanvasRegion(null, fullGc = true)
        }
        findViewById<View>(R.id.btnMore).setOnClickListener { dialogs.showCommandSheet() }
        findViewById<View>(R.id.btnStopRecording).setOnClickListener { stopRecording() }

        tvZoom.setOnClickListener {
            val z = inkCanvas.viewport.zoom
            val nextZoom = when {
                z < 1.15f -> 1.25f
                z < 1.40f -> 1.50f
                z < 1.85f -> 2.00f
                else -> 1.00f
            }
            inkCanvas.setDiscreteZoom(nextZoom)
        }
        tvZoom.setOnLongClickListener {
            inkCanvas.resetZoom()
            true
        }

        findViewById<View>(R.id.btnSelCut).setOnClickListener { cutSelection() }
        findViewById<View>(R.id.btnSelCopy).setOnClickListener { copySelection() }
        findViewById<View>(R.id.btnSelDuplicate).setOnClickListener { duplicateSelection() }
        findViewById<View>(R.id.btnSelDelete).setOnClickListener { deleteSelection() }
        findViewById<View>(R.id.btnSelColor).setOnClickListener { dialogs.showRecolorSelectionDialog() }
        findViewById<View>(R.id.btnSelToText).setOnClickListener { convertSelectionToText() }
        findViewById<View>(R.id.btnSelLayer).setOnClickListener { dialogs.showMoveSelectionToLayerDialog() }
        findViewById<View>(R.id.btnSelDone).setOnClickListener { exitSelection() }

        inkCanvas.listener = object : InkCanvasView.Listener {
            override fun onSelectionTransformed(transform: Affine) {
                val before = currentPage()
                commitPageEdit(before, SelectionOps.transform(before, selection, transform))
                inkCanvas.setSelection(selection)
            }

            override fun onSelectionDismissed() = exitSelection()

            override fun onSwipe(direction: Int) {
                if (app.fingerSwipePaging) {
                    if (direction > 0) nextPage(appendAtEnd = false) else prevPage()
                }
            }

            override fun onTap(pageX: Float, pageY: Float) = handleTap(pageX, pageY, byPen = false)

            override fun onMultiFingerTap(fingers: Int) {
                if (!app.multiFingerUndo) return
                if (fingers == 2) undo() else if (fingers >= 3) redo()
            }

            override fun onViewportChanged(viewport: Viewport) {
                applyPenInputStyle()
                updateExcludeRects()
                updateZoomLabel()
            }

            override fun onRulerMoved(ruler: Ruler) = Unit
        }

        inkCanvas.post {
            migrateLegacyCoords()
            val startPage = intent.getIntExtra(EXTRA_PAGE_INDEX, -1)
                .takeIf { it >= 0 } ?: note.lastPageIndex.coerceIn(0, (note.pages.size - 1).coerceAtLeast(0))
            loadPage(startPage)
            setupPenInput()
        }
    }

    private fun onPresetSlotTapped(index: Int) {
        if (index !in tools.presets.indices) return
        val now = SystemClock.uptimeMillis()
        val alreadyActive = tools.activePresetIndex() == index
        if (alreadyActive && now - lastToolTapUptime > 280L) {
            val p = tools.presets[index]
            dialogs.showPenSettingsDialog(
                highlighter = p.tool == Tool.HIGHLIGHTER,
                target = if (p.tool == Tool.HIGHLIGHTER) Tool.HIGHLIGHTER else Tool.PEN,
                presetSlotIndex = index,
            )
        } else {
            lastToolTapUptime = now
            toolBeforeAutoLasso = null
            tools = tools.applyPreset(tools.presets[index])
            applyTools(refreshUi = true)
        }
    }

    private fun saveCurrentToPreset(index: Int) {
        if (index !in tools.presets.indices) return
        tools = tools.savePreset(index)
        applyTools(refreshUi = true)
        showStatus("已存入槽位 ${index + 1}")
    }

    private fun onCoreToolTapped(tool: Tool) {
        val now = SystemClock.uptimeMillis()
        if (tools.tool == tool && now - lastToolTapUptime > 280L) {
            when (tool) {
                Tool.PEN -> dialogs.showPenSettingsDialog(highlighter = false, target = Tool.PEN)
                Tool.HIGHLIGHTER -> dialogs.showPenSettingsDialog(highlighter = true, target = Tool.HIGHLIGHTER)
                Tool.ERASER -> dialogs.showEraserSettingsDialog()
                else -> Unit
            }
        } else {
            lastToolTapUptime = now
            selectTool(tool)
        }
    }

    // region 画笔通道挂载与零阻塞 EPD 刷新协调

    private fun setupPenInput() {
        val rect = inkCanvas.visiblePageRect()
        if (rect.isEmpty) rect.set(0, 0, inkCanvas.width, inkCanvas.height)

        val input = PenInputFactory.create(preferOnyx = app.preferOnyx, stylusOnly = app.stylusOnly)
        penInput = input
        lastPenRegion = null

        val listener = object : PenInputListener {
            override fun onPenDown() {
                handler.removeCallbacks(penUpFlushFallback)
                inkCanvas.setPenDown(true)
                lastPenMoveUptime = SystemClock.uptimeMillis()
                lastPenMovePoint = null
                spaceStartY = null
                clearShapeHoldState()

                if (eraserPreviewShown) {
                    eraserPreviewShown = false
                    handler.removeCallbacks(hideEraserPreview)
                    inkCanvas.hideEraserCursor()
                }
            }

            override fun onDrawing(points: List<InkPoint>) {
                if (points.isEmpty()) {
                    inkCanvas.setPenDown(false)
                    clearShapeHoldState()
                    if (tools.tool == Tool.SPACE) {
                        spaceStartY = null
                        inkCanvas.clearSpaceGuide()
                    }
                }
                val pts = inkCanvas.toPage(points)
                val isHardwareBypass = input.isHardwareBypass
                when (tools.tool) {
                    Tool.PEN, Tool.HIGHLIGHTER -> {
                        if (pts.isEmpty() || !startsOnPage(pts)) {
                            inkCanvas.setTransientStroke(null)
                            return
                        }
                        if (app.shapeHold) {
                            val snapped = holdSnappedResult
                            val base = holdBasePoints
                            if (snapped != null && base != null && !isHardwareBypass) {
                                val stretched = ShapeRecognizer.stretch(snapped.kind, base, pts.last())
                                val dynamicStroke = newStroke(stretched)
                                holdSnappedStroke = dynamicStroke
                                inkCanvas.setTransientStroke(dynamicStroke)
                                return
                            }
                            val now = SystemClock.uptimeMillis()
                            val cur = pts.last()
                            val prev = lastPenMovePoint
                            val holdRadius = 18f * resources.displayMetrics.density
                            if (prev == null || hypot(cur.x - prev.x, cur.y - prev.y) > holdRadius) {
                                lastPenMovePoint = cur
                                lastPenMoveUptime = now
                                shapeHoldJob?.let { handler.removeCallbacks(it) }
                                val job = Runnable {
                                    if (inkCanvas.isPenDown() && pts.size >= 4) {
                                        val res = ShapeRecognizer.recognize(pts)
                                        if (res != null) {
                                            holdSnappedResult = res
                                            holdBasePoints = pts.toList()
                                            val s = newStroke(res.points)
                                            holdSnappedStroke = s
                                            if (!isHardwareBypass) inkCanvas.setTransientStroke(s)
                                            inkCanvas.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        }
                                    }
                                }
                                shapeHoldJob = job
                                handler.postDelayed(job, 420L)
                            }
                        }
                        if (!isHardwareBypass) {
                            inkCanvas.setTransientStroke(newStroke(pts))
                        }
                    }
                    Tool.SHAPE -> if (!isHardwareBypass) {
                        inkCanvas.setTransientStroke(if (pts.isEmpty() || !startsOnPage(pts)) null else newStroke(pts))
                    }
                    Tool.ERASER -> if (!isHardwareBypass) liveErase(pts)
                    Tool.LASSO -> if (!isHardwareBypass) inkCanvas.setLassoPath(pts)
                    Tool.SPACE -> {
                        if (pts.isNotEmpty()) {
                            val splitY = spaceStartY ?: pts.first().y.also { spaceStartY = it }
                            val deltaY = pts.last().y - splitY
                            inkCanvas.setSpaceGuide(splitY, deltaY)
                        } else {
                            spaceStartY = null
                            inkCanvas.clearSpaceGuide()
                        }
                    }
                    Tool.TEXT -> Unit
                }
            }

            override fun onStroke(points: List<InkPoint>) {
                inkCanvas.setPenDown(false)
                inkCanvas.setTransientStroke(null)
                val readyHoldStroke = holdSnappedStroke
                clearShapeHoldState()

                if (points.isEmpty()) {
                    if (tools.tool == Tool.SPACE) {
                        spaceStartY = null
                        inkCanvas.clearSpaceGuide()
                    }
                    return
                }
                val pts = inkCanvas.toPage(points)
                val inkTool = tools.tool == Tool.PEN || tools.tool == Tool.HIGHLIGHTER ||
                    tools.tool == Tool.SHAPE || tools.tool == Tool.TEXT
                if (inkTool && !startsOnPage(pts)) {
                    flushCanvasRegion(null)
                    return
                }

                if (readyHoldStroke != null && (tools.tool == Tool.PEN || tools.tool == Tool.HIGHLIGHTER)) {
                    commitStroke(readyHoldStroke, needsImmediateEpdFlush = true)
                    return
                }

                when (tools.tool) {
                    Tool.PEN, Tool.HIGHLIGHTER, Tool.SHAPE -> handleInk(pts)
                    Tool.ERASER -> finishErase(pts)
                    Tool.LASSO -> if (isTap(pts)) {
                        inkCanvas.setLassoPath(emptyList())
                        flushCanvasRegion(null)
                        handleTap(pts[0].x, pts[0].y, byPen = true)
                    } else {
                        finishLasso(pts)
                    }
                    Tool.SPACE -> {
                        inkCanvas.clearSpaceGuide()
                        val splitY = spaceStartY ?: pts.firstOrNull()?.y
                        spaceStartY = null
                        if (splitY != null && pts.size >= 2) {
                            val deltaY = pts.last().y - splitY
                            if (abs(deltaY) >= 12f) {
                                val before = currentPage()
                                val res = VerticalSpaceOp.shift(before, splitY, deltaY)
                                if (res.movedCount > 0 && abs(res.appliedDeltaY) >= 1f) {
                                    commitPageEdit(before, res.page)
                                    val px = abs(res.appliedDeltaY).roundToInt()
                                    showStatus(
                                        if (res.appliedDeltaY > 0f) "已向下插入 ${px}px 空间"
                                        else "已向上收缩 ${px}px 空间",
                                    )
                                } else {
                                    showStatus("下方无内容可移动")
                                }
                            }
                        }
                    }
                    Tool.TEXT -> handleTap(pts[0].x, pts[0].y, byPen = true)
                }
            }

            override fun onErasing(points: List<InkPoint>) {
                if (points.isEmpty()) inkCanvas.setPenDown(false)
                if (!input.isHardwareBypass) {
                    liveErase(inkCanvas.toPage(points))
                }
            }

            override fun onErase(points: List<InkPoint>) {
                inkCanvas.setPenDown(false)
                finishErase(inkCanvas.toPage(points))
            }

            override fun onAltDrawing(points: List<InkPoint>) {
                if (points.isEmpty()) inkCanvas.setPenDown(false)
                val pts = inkCanvas.toPage(points)
                when (app.stylusButtonAction) {
                    StylusButtonAction.LASSO -> inkCanvas.setLassoPath(pts)
                    StylusButtonAction.HIGHLIGHTER ->
                        inkCanvas.setTransientStroke(if (pts.isEmpty()) null else highlighterStroke(pts))
                    else -> Unit
                }
            }

            override fun onAltStroke(points: List<InkPoint>) {
                inkCanvas.setPenDown(false)
                inkCanvas.setTransientStroke(null)
                val pts = inkCanvas.toPage(points)
                when (app.stylusButtonAction) {
                    StylusButtonAction.LASSO -> {
                        switchToLassoTemporarily()
                        finishLasso(pts)
                        if (selection.isEmpty) {
                            toolBeforeAutoLasso?.let { tools = tools.copy(tool = it); applyTools(refreshUi = true) }
                            toolBeforeAutoLasso = null
                        }
                    }
                    StylusButtonAction.HIGHLIGHTER -> {
                        val smoothed = InkFilter.smooth(pts)
                        commitStroke(highlighterStroke(smoothed), needsImmediateEpdFlush = true)
                    }
                    else -> Unit
                }
            }

            override fun onHover(x: Float, y: Float, eraser: Boolean) {
                if (isEink) return
                val px = inkCanvas.toPageX(x); val py = inkCanvas.toPageY(y)
                val r = if (eraser || tools.tool == Tool.ERASER) tools.eraserRadius else tools.activeWidth / 2f
                inkCanvas.setHover(px, py, r)
            }

            override fun onHoverExit() = inkCanvas.clearHover()

            override fun onHardwarePenUpRefresh(refreshRect: RectF?) {
                handler.removeCallbacks(penUpFlushFallback)
                flushPendingHardwarePenUp(refreshRect)
            }
        }

        inkCanvas.stylusOnly = app.stylusOnly
        try {
            input.attach(inkCanvas, rect, listener)
        } catch (t: Throwable) {
            // 若定制固件上 TouchHelper.create 异常，安全回退到标准触控通道，绝不崩溃闪退
            val fallback = com.adnote.pen.MotionPenInput(stylusOnly = app.stylusOnly)
            penInput = fallback
            fallback.attach(inkCanvas, rect, listener)
        }
        val activeInput = penInput ?: return
        activeInput.setGestureDelegate({ inkCanvas.handleGesture(it) }, { inkCanvas.wantsFinger(it) })
        activeInput.setStylusButtonAction(app.stylusButtonAction)
        activeInput.setMoveCallbackEnabled(app.shapeHold)
        applyPenInputStyle()
        refreshPenEnabled()
        updateExcludeRects()
    }

    private fun clearShapeHoldState() {
        shapeHoldJob?.let { handler.removeCallbacks(it) }
        shapeHoldJob = null
        holdSnappedResult = null
        holdBasePoints = null
        holdSnappedStroke = null
    }

    private fun shouldRenderRaw(): Boolean =
        tools.tool != Tool.TEXT && tools.tool != Tool.SPACE && overlayDepth == 0 && selection.isEmpty

    private fun flushPendingHardwarePenUp(refreshRect: RectF?) {
        val dirty = pendingPenUpDirtyRect ?: refreshRect?.let {
            Rect(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt())
        } ?: return
        pendingPenUpDirtyRect = null
        val inUse = penInput ?: return
        inUse.setRenderEnabled(false)
        inkCanvas.doAfterNextDraw {
            EinkRefresher.refreshHandwritingPenUp(inkCanvas, dirty)
            inUse.setRenderEnabled(shouldRenderRaw())
        }
    }

    /**
     * 零阻塞局部刷新：保持底层触控输入读取器开启（不丢笔），仅刷新指定脏矩形或整页。
     */
    private fun flushCanvasRegion(dirty: Rect?, fullGc: Boolean = false) {
        val input = penInput
        if (input != null && input.isHardwareBypass) {
            input.setRenderEnabled(false)
            inkCanvas.doAfterNextDraw {
                if (fullGc) EinkRefresher.fullRefresh(inkCanvas)
                else EinkRefresher.refreshRegion(inkCanvas, dirty)
                input.setRenderEnabled(shouldRenderRaw())
            }
        } else {
            inkCanvas.doAfterNextDraw {
                if (fullGc) EinkRefresher.fullRefresh(inkCanvas)
                else EinkRefresher.refreshRegion(inkCanvas, dirty)
            }
        }
    }

    // endregion

    // region 工具与画笔状态

    fun currentNote(): Note = note
    fun currentPage(): Page = inkCanvas.getPage() ?: note.pages[currentPageIndex]
    fun currentPageIndex(): Int = currentPageIndex
    fun currentTools(): ToolState = tools
    fun currentPdfRenderer(): PdfPageRenderer? = pdfRenderer
    fun currentAssets(): BitmapAssets = assets
    fun canvasViewportScale(): Float = inkCanvas.viewport.scale
    fun hasRulerOnCanvas(): Boolean = inkCanvas.getRuler() != null
    fun audioPlayer(): AudioPlayer = player

    fun selectTool(tool: Tool) {
        toolBeforeAutoLasso = null
        if (tools.tool == tool) return
        tools = tools.copy(tool = tool)
        applyTools(refreshUi = true)
    }

    fun updateToolState(next: ToolState) {
        tools = next
        applyTools(refreshUi = true)
    }

    fun changeDockPosition(chosen: DockPosition) {
        if (chosen == tools.dockPosition) return
        tools = tools.copy(dockPosition = chosen)
        barController.applyDockPosition(chosen)
        barController.renderState(tools)
        app.saveToolState(tools)
        showStatus("已切换为：${chosen.displayName}")
    }

    fun enterZenMode() {
        barController.enterZenMode()
        showStatus("已进入全屏模式，点右上角恢复工具栏")
    }

    private fun applyTools(refreshUi: Boolean) {
        if (tools.tool != Tool.ERASER) inkCanvas.hideEraserCursor()
        if (tools.tool != Tool.LASSO) {
            inkCanvas.setLassoPath(emptyList())
            exitSelection()
        }
        if (tools.tool != Tool.SPACE) {
            spaceStartY = null
            inkCanvas.clearSpaceGuide()
        }
        applyPenInputStyle()
        barController.renderState(tools)
        if (refreshUi) app.saveToolState(tools)
    }

    private fun applyPenInputStyle() {
        val input = penInput ?: return
        val tool = tools.tool
        val writing = tool == Tool.PEN || tool == Tool.HIGHLIGHTER || tool == Tool.SHAPE
        val scale = inkCanvas.viewport.scale
        val density = resources.displayMetrics.density
        val page = note.pages.getOrNull(currentPageIndex)
        val plainPaper = page != null && !note.isPdf && page.backgroundImage == null && page.template == PageTemplate.BLANK

        runCatching {
            when {
                tool == Tool.ERASER && plainPaper -> {
                    input.setEraserTrailStyle()
                    input.setStrokeColor(android.graphics.Color.WHITE)
                    input.setStrokeWidth(tools.eraserRadius * 2f * scale)
                }
                tool == Tool.ERASER || tool == Tool.LASSO -> {
                    input.setDashStyle()
                    input.setStrokeColor(StrokePainter.parseColor(GUIDE_COLOR))
                    input.setStrokeWidth(1.5f * density)
                }
                tool == Tool.HIGHLIGHTER -> {
                    input.setPenStyle(PenType.HIGHLIGHTER)
                    input.setStrokeColor(StrokePainter.EINK_HIGHLIGHTER_GRAY)
                    input.setStrokeWidth(tools.highlighterWidth * scale)
                }
                else -> {
                    input.setPenStyle(tools.activePen)
                    input.setStrokeColor(StrokePainter.mapToEinkInkColor(tools.activeColor))
                    input.setStrokeWidth(tools.activeWidth * scale)
                }
            }
            input.setRenderEnabled(shouldRenderRaw())
            input.setPredictionEnabled(writing)
            input.setMoveCallbackEnabled(tool == Tool.SPACE || (app.shapeHold && (tool == Tool.PEN || tool == Tool.HIGHLIGHTER)))
        }
    }

    // endregion

    // region 落笔、几何规整、擦除与撤销

    fun activeLayerId(): Int {
        val p = currentPage()
        val id = activeLayers[p.id]
        return if (id != null && p.layers.any { it.id == id }) id else p.layers.lastOrNull()?.id ?: 0
    }

    fun setActiveLayerId(id: Int) { activeLayers[currentPage().id] = id }
    fun clearActiveLayerOverride() { activeLayers.remove(currentPage().id) }

    private fun activeLayerVisible(): Boolean =
        currentPage().layers.firstOrNull { it.id == activeLayerId() }?.visible ?: true

    private fun history(): EditHistory<Page> {
        val pageId = note.pages.getOrNull(currentPageIndex)?.id ?: ""
        return histories.getOrPut(pageId) { EditHistory() }
    }

    private fun newStroke(points: List<InkPoint>): Stroke = tools.newStroke(points).copy(layer = activeLayerId())

    private fun highlighterStroke(points: List<InkPoint>): Stroke =
        Stroke(points = points, width = tools.highlighterWidth, color = tools.highlighterColor,
            pen = PenType.HIGHLIGHTER, layer = activeLayerId())

    private fun startsOnPage(points: List<InkPoint>): Boolean =
        inkCanvas.isOnPage(points[0].x, points[0].y, slop = 4f / inkCanvas.viewport.scale)

    fun commitPageEdit(before: Page, after: Page, dirtyBounds: FloatArray? = null) {
        if (after === before) return
        val viewDirty = inkCanvas.updatePage(after, dirtyBounds)
        flushCanvasRegion(viewDirty)
        history().record(before)
        onPageChanged()
    }

    private fun commitStroke(stroke: Stroke, needsImmediateEpdFlush: Boolean) {
        if (!activeLayerVisible()) {
            showStatus("当前图层已隐藏，请在工具箱「图层管理」中开启显示")
            flushCanvasRegion(null)
            return
        }
        val before = currentPage()
        val viewDirty = inkCanvas.addStroke(stroke)
        history().record(before)
        onPageChanged()

        val input = penInput
        if (needsImmediateEpdFlush || input == null || !input.isHardwareBypass) {
            handler.removeCallbacks(penUpFlushFallback)
            pendingPenUpDirtyRect = null
            flushCanvasRegion(viewDirty)
        } else {
            // 文石普通书写：累积本笔脏矩形，交由停笔 160ms 的 onHardwarePenUpRefresh（或 210ms 兜底定时器）批量无感刷新
            val prev = pendingPenUpDirtyRect
            pendingPenUpDirtyRect = if (prev == null) Rect(viewDirty) else prev.apply { union(viewDirty) }
            handler.removeCallbacks(penUpFlushFallback)
            handler.postDelayed(penUpFlushFallback, 210L)
        }
    }

    private fun onPageChanged() {
        syncCurrentPageFromCanvas()
        scheduleSave()
        updateUndoRedo()
    }

    private fun handleInk(rawPoints: List<InkPoint>) {
        var pts = rawPoints
        var replaced = false

        inkCanvas.getRuler()?.snap(pts)?.let { pts = it; replaced = true }

        if (!replaced && tools.tool == Tool.SHAPE) {
            ShapeRecognizer.recognize(pts)?.let { pts = it.points; replaced = true }
        }
        if (!replaced && (tools.tool == Tool.PEN || tools.tool == Tool.HIGHLIGHTER) && app.shapeHold) {
            val d = TemplateLayout.density(inkCanvas.width)
            val k = ShapeRecognizer.holdStartIndex(pts, holdMs = 450L, radius = 20f * d)
            val wallHoldMs = SystemClock.uptimeMillis() - lastPenMoveUptime
            if (k > 0) {
                ShapeRecognizer.recognize(pts.subList(0, k + 1))?.let { pts = it.points; replaced = true }
            } else if (wallHoldMs >= 450L) {
                ShapeRecognizer.recognize(pts)?.let { pts = it.points; replaced = true }
            }
        }
        if (!replaced && tools.tool == Tool.PEN && app.scratchOut) {
            val p = currentPage()
            val layer = activeLayerId()
            val targets = ScratchOut.targets(p.strokes.filter { it.layer == layer }, pts)
            if (targets.isNotEmpty()) {
                val removed = p.strokes.filter { it.id in targets }
                val dirty = unionBounds(StrokeGeometry.bounds(removed), eraserPathBounds(pts, tools.penWidth * 2f))
                commitPageEdit(p, p.copy(strokes = p.strokes.filterNot { it.id in targets }), dirtyBounds = dirty)
                return
            }
        }

        // 非几何替换的手写轨迹经过速度自适应平滑滤波，消除毛刺锯齿并生成真实笔锋
        if (!replaced) {
            pts = InkFilter.smooth(pts)
        }
        commitStroke(newStroke(pts), needsImmediateEpdFlush = replaced || tools.tool == Tool.HIGHLIGHTER)
    }

    private fun isTap(points: List<InkPoint>): Boolean {
        val slop = 12f / inkCanvas.viewport.scale
        return points.maxOf { it.x } - points.minOf { it.x } < slop &&
            points.maxOf { it.y } - points.minOf { it.y } < slop
    }

    private fun handleTap(x: Float, y: Float, byPen: Boolean) {
        val curPage = currentPage()
        if (!byPen && curPage.template == PageTemplate.TODO && toggleTodoCheckboxAt(curPage, x, y)) {
            return
        }
        val hit = TextLayout.hit(curPage, x, y)
        if (hit != null && hit.linkPageId == null) {
            val toggled = NoteStamps.toggleChecklistPrefix(hit.text)
            if (toggled != null && x <= hit.x + hit.size * 1.8f) {
                val after = curPage.copy(
                    texts = curPage.texts.map { if (it.id == hit.id) it.copy(text = toggled) else it },
                )
                commitPageEdit(curPage, after)
                return
            }
        }
        if (tools.tool == Tool.TEXT && byPen) {
            dialogs.showTextDialog(hit, x, y)
            return
        }
        val link = hit?.linkPageId
        if (link != null) {
            val target = note.pages.indexOfFirst { it.id == link }
            if (target >= 0) goToPage(target) else showStatus("链接的目标页已删除")
            return
        }
        if (tools.tool == Tool.TEXT) dialogs.showTextDialog(hit, x, y)
    }

    private fun toggleTodoCheckboxAt(p: Page, x: Float, y: Float): Boolean {
        val d = TemplateLayout.density(p.width)
        val boxLeft = 60f * d
        val boxSize = 26f * d
        if (x !in (boxLeft - 14f * d)..(boxLeft + boxSize + 14f * d)) return false
        val firstRowY = 174f * d
        val spacing = 64f * d
        if (y < firstRowY - boxSize - 20f * d) return false
        val row = Math.round((y - (firstRowY - boxSize / 2f - 12f * d)) / spacing)
        val rowLineY = firstRowY + row * spacing
        if (rowLineY > p.height - 60f * d) return false
        val boxTop = rowLineY - boxSize - 12f * d
        val cy = boxTop + boxSize / 2f
        if (abs(y - cy) > boxSize) return false

        val existing = p.strokes.firstOrNull { s ->
            val b = StrokeGeometry.bounds(s)
            val scx = (b[0] + b[2]) / 2f
            val scy = (b[1] + b[3]) / 2f
            scx in boxLeft..(boxLeft + boxSize) && scy in boxTop..(boxTop + boxSize) &&
                (b[2] - b[0]) <= boxSize * 1.8f && (b[3] - b[1]) <= boxSize * 1.8f
        }
        val dirty = floatArrayOf(boxLeft - 12f, boxTop - 12f, boxLeft + boxSize + 12f, boxTop + boxSize + 12f)
        if (existing != null) {
            commitPageEdit(p, p.copy(strokes = p.strokes.filterNot { it.id == existing.id }), dirtyBounds = dirty)
        } else {
            val checkPts = listOf(
                InkPoint(boxLeft + boxSize * 0.18f, boxTop + boxSize * 0.55f, 0.75f),
                InkPoint(boxLeft + boxSize * 0.44f, boxTop + boxSize * 0.82f, 0.85f),
                InkPoint(boxLeft + boxSize * 0.88f, boxTop + boxSize * 0.20f, 0.70f),
            )
            val checkStroke = Stroke(points = checkPts, width = 3.5f * d, color = "#000000", pen = PenType.MARKER, layer = activeLayerId())
            commitPageEdit(p, p.copy(strokes = p.strokes + checkStroke), dirtyBounds = dirty)
        }
        return true
    }

    private fun applyErase(path: List<InkPoint>): Rect? {
        if (path.isEmpty() || !activeLayerVisible()) return null
        val p = currentPage()
        val layer = activeLayerId()
        val editable = p.strokes.filter { it.layer == layer }
        val radius = tools.eraserRadius
        val pathBounds = eraserPathBounds(path, radius)
        val next: List<Stroke>
        val changed: List<Stroke>
        when (tools.eraserMode) {
            EraserMode.PARTIAL -> {
                val erased = Eraser.erasePartial(editable, path, radius)
                if (erased === editable) {
                    return if (pathBounds != null) inkCanvas.updatePage(p, dirty = pathBounds) else null
                }
                next = p.strokes.filter { it.layer != layer } + erased
                val kept = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Stroke, Boolean>())
                kept.addAll(erased)
                changed = editable.filter { it !in kept }
            }
            EraserMode.STROKE -> {
                val hit = Eraser.hitStrokes(editable, path, radius)
                if (hit.isEmpty()) {
                    return if (pathBounds != null) inkCanvas.updatePage(p, dirty = pathBounds) else null
                }
                next = p.strokes.filterNot { it.id in hit }
                changed = editable.filter { it.id in hit }
            }
        }
        val dirty = unionBounds(StrokeGeometry.bounds(changed), pathBounds)
        return inkCanvas.updatePage(p.copy(strokes = next), dirty = dirty)
    }

    private fun eraserPathBounds(path: List<InkPoint>, radius: Float): FloatArray? {
        if (path.isEmpty()) return null
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (pt in path) {
            if (pt.x < minX) minX = pt.x
            if (pt.x > maxX) maxX = pt.x
            if (pt.y < minY) minY = pt.y
            if (pt.y > maxY) maxY = pt.y
        }
        return floatArrayOf(minX - radius, minY - radius, maxX + radius, maxY + radius)
    }

    private fun unionBounds(a: FloatArray?, b: FloatArray?): FloatArray? {
        if (a == null) return b
        if (b == null) return a
        return floatArrayOf(minOf(a[0], b[0]), minOf(a[1], b[1]), maxOf(a[2], b[2]), maxOf(a[3], b[3]))
    }

    private fun liveErase(points: List<InkPoint>) {
        if (points.isEmpty()) {
            if (eraseSnapshot != null) finishErase(emptyList()) else inkCanvas.hideEraserCursor()
            return
        }
        val last = points.last()
        inkCanvas.setEraserCursor(last.x, last.y, tools.eraserRadius)
        if (eraseSnapshot == null) {
            eraseSnapshot = currentPage()
            erasedUpTo = 0
            EinkRefresher.enterFastInteractiveMode(inkCanvas)
        }
        applyErase(points.subList((erasedUpTo - 1).coerceIn(0, points.size), points.size))
        erasedUpTo = points.size
    }

    private fun finishErase(points: List<InkPoint>) {
        inkCanvas.hideEraserCursor()
        val before = eraseSnapshot ?: currentPage()
        val wasLive = eraseSnapshot != null
        val remaining = if (!wasLive) points else points.subList(
            (erasedUpTo - 1).coerceIn(0, points.size), points.size
        )
        eraseSnapshot = null
        erasedUpTo = 0
        if (wasLive) EinkRefresher.exitFastInteractiveMode(inkCanvas)
        val viewDirty = applyErase(remaining)
        flushCanvasRegion(viewDirty)
        if (currentPage() !== before) {
            history().record(before)
            onPageChanged()
        }
    }

    fun flashEraserPreview() {
        val vp = inkCanvas.viewport
        val p = currentPage()
        val cx = vp.toPageX(vp.viewW / 2f).coerceIn(0f, p.width.toFloat())
        val cy = vp.toPageY(vp.viewH / 2f).coerceIn(0f, p.height.toFloat())
        handler.removeCallbacks(hideEraserPreview)
        inkCanvas.setEraserCursor(cx, cy, tools.eraserRadius)
        eraserPreviewShown = true
        handler.postDelayed(hideEraserPreview, 1200L)
    }

    private fun undo() {
        exitSelection()
        val cur = currentPage()
        val prev = history().undo(cur) ?: return
        val restored = withCurrentSettings(prev)
        val viewDirty = inkCanvas.updatePage(restored)
        flushCanvasRegion(viewDirty)
        onPageChanged()
    }

    private fun redo() {
        exitSelection()
        val cur = currentPage()
        val next = history().redo(cur) ?: return
        val restored = withCurrentSettings(next)
        val viewDirty = inkCanvas.updatePage(restored)
        flushCanvasRegion(viewDirty)
        onPageChanged()
    }

    private fun withCurrentSettings(snapshot: Page): Page {
        val cur = note.pages.getOrNull(currentPageIndex) ?: return snapshot
        return cur.copy(
            height = snapshot.height,
            strokes = snapshot.strokes,
            texts = snapshot.texts,
            images = snapshot.images,
            tapes = snapshot.tapes,
            layers = snapshot.layers,
        )
    }

    private fun updateUndoRedo() {
        val h = history()
        barController.updateUndoRedo(h.canUndo, h.canRedo)
    }

    fun confirmClearPage() {
        val p = currentPage()
        if (p.strokes.isEmpty() && p.texts.isEmpty() && p.images.isEmpty() && p.tapes.isEmpty()) {
            showStatus("本页已是空白")
            return
        }
        presentModal(
            AlertDialog.Builder(this)
                .setTitle("清空本页内容？")
                .setMessage("本页笔迹、文字和图片将被清空（可通过「撤销」恢复）。")
                .setPositiveButton("清空") { _, _ ->
                    exitSelection()
                    val before = currentPage()
                    commitPageEdit(before, before.copy(strokes = emptyList(), texts = emptyList(), images = emptyList(), tapes = emptyList()))
                }
                .setNegativeButton("取消", null)
        )
    }

    // endregion

    // region 套索选区

    private fun finishLasso(points: List<InkPoint>) {
        inkCanvas.setLassoPath(emptyList())
        val layer = activeLayerId()
        val sel = SelectionOps.lasso(currentPage(), points, if (activeLayerVisible()) setOf(layer) else emptySet())
        if (sel.isEmpty) {
            flushCanvasRegion(null)
            showStatus("未圈中当前图层的内容")
            return
        }
        enterSelection(sel)
    }

    private fun enterSelection(sel: Selection) {
        selection = sel
        inkCanvas.setSelection(sel)
        tvSelectionInfo.text = "已选 ${sel.size} 项"
        layoutSelectionBar.visibility = View.VISIBLE
        refreshPenEnabled()
        updateExcludeRects()
        EinkRefresher.refreshCanvasPartial(inkCanvas)
    }

    private fun exitSelection(restoreTool: Boolean = true) {
        if (selection.isEmpty) return
        selection = Selection.EMPTY
        inkCanvas.clearSelection()
        layoutSelectionBar.visibility = View.GONE
        refreshPenEnabled()
        updateExcludeRects()
        if (!restoreTool) return
        val previous = toolBeforeAutoLasso
        toolBeforeAutoLasso = null
        if (previous != null && tools.tool == Tool.LASSO) {
            tools = tools.copy(tool = previous)
            applyTools(refreshUi = true)
        }
    }

    private fun switchToLassoTemporarily() {
        if (tools.tool == Tool.LASSO) return
        toolBeforeAutoLasso = tools.tool
        tools = tools.copy(tool = Tool.LASSO)
        applyTools(refreshUi = true)
    }

    private fun deleteSelection() {
        val before = currentPage()
        val sel = selection
        exitSelection()
        commitPageEdit(before, SelectionOps.delete(before, sel))
    }

    private fun copySelection() {
        app.clipboard = SelectionOps.copy(currentPage(), selection, note.id)
        showStatus("已拷贝 ${selection.size} 项（长按套索或打开工具箱可粘贴）")
    }

    private fun cutSelection() {
        copySelection()
        deleteSelection()
    }

    private fun duplicateSelection() {
        val before = currentPage()
        val clip = SelectionOps.copy(before, selection, note.id)
        val (after, newSel) = SelectionOps.paste(before, clip, activeLayerId(), 40f, 40f)
        exitSelection(restoreTool = false)
        commitPageEdit(before, after)
        enterSelection(newSel)
    }

    fun clipboardPaste() {
        val clip = app.clipboard ?: run {
            showStatus("剪贴板为空")
            return
        }
        val vp = inkCanvas.viewport
        val before = currentPage()
        val (dx, dy) = SelectionOps.offsetToCenter(clip, before.width, vp.toPageX(vp.viewW / 2f), vp.toPageY(vp.viewH / 2f))
        val (after, newSel) = SelectionOps.paste(before, clip, activeLayerId(), dx, dy) { path ->
            repo.copyAsset(clip.sourceNoteId, path, note.id)
        }
        switchToLassoTemporarily()
        commitPageEdit(before, after)
        enterSelection(newSel)
    }

    fun recolorSelectionTo(hex: String) {
        val before = currentPage()
        commitPageEdit(before, SelectionOps.recolor(before, selection, hex))
        inkCanvas.setSelection(selection)
    }

    fun moveSelectionToLayerId(targetLayer: Int) {
        val before = currentPage()
        val sel = selection
        val after = before.copy(
            strokes = before.strokes.map { if (it.id in sel.strokes) it.copy(layer = targetLayer) else it },
            texts = before.texts.map { if (it.id in sel.texts) it.copy(layer = targetLayer) else it },
            images = before.images.map { if (it.id in sel.images) it.copy(layer = targetLayer) else it },
            tapes = before.tapes.map { if (it.id in sel.tapes) it.copy(layer = targetLayer) else it },
        )
        exitSelection()
        commitPageEdit(before, after)
    }

    private fun convertSelectionToText() {
        val before = currentPage()
        val sel = selection
        val strokes = before.strokes.filter { it.id in sel.strokes && it.pen != PenType.HIGHLIGHTER }
        if (strokes.isEmpty()) {
            showStatus("选区内无手写笔迹")
            return
        }
        showStatus("正在识别选区文字…")
        lifecycleScope.launch {
            val result = app.recognizer.recognize(Page(width = before.width, height = before.height, strokes = strokes))
            val text = result.getOrNull()?.trim()
            if (text.isNullOrEmpty()) {
                showStatus(result.exceptionOrNull()?.message ?: "未识别出文字")
                return@launch
            }
            val b = SelectionOps.bounds(
                before.copy(strokes = strokes, texts = emptyList(), images = emptyList()),
                Selection(strokes = strokes.map { it.id }.toSet()),
            ) ?: return@launch
            val lines = text.lines().size.coerceAtLeast(1)
            val size = ((b[3] - b[1]) / lines / TextLayout.LINE_HEIGHT).coerceIn(20f, 96f)
            val box = TextBox(
                x = b[0], y = b[1], text = text, size = size, color = strokes.first().color,
                layer = strokes.first().layer, maxWidth = (b[2] - b[0]).coerceAtLeast(size * 4),
            )
            val cur = currentPage()
            exitSelection()
            commitPageEdit(
                cur,
                cur.copy(
                    strokes = cur.strokes.filterNot { it.id in sel.strokes && it.pen != PenType.HIGHLIGHTER },
                    texts = cur.texts + box,
                ),
            )
        }
    }

    // endregion

    // region 图片、背景、标尺、录音

    fun launchPickImage() = pickImage.launch(arrayOf("image/*"))

    fun launchPickBackground(allPages: Boolean) {
        pendingBackgroundAll = allPages
        pickBackground.launch(arrayOf("image/*", "application/pdf"))
    }

    private fun insertImage(uri: Uri) {
        lifecycleScope.launch {
            val imported = runCatching {
                withContext(Dispatchers.IO) { ImageImporter.importImage(this@EditorActivity, uri, repo, note.id) }
            }.getOrElse {
                showStatus("插入图片失败：${it.message}")
                return@launch
            }
            val before = currentPage()
            val vp = inkCanvas.viewport
            val w = minOf(imported.width.toFloat(), before.width * 0.6f)
            val h = w * imported.height / imported.width
            val cx = vp.toPageX(vp.viewW / 2f); val cy = vp.toPageY(vp.viewH / 2f)
            val item = ImageItem(
                path = imported.path, x = (cx - w / 2f).coerceAtLeast(0f), y = (cy - h / 2f).coerceAtLeast(0f),
                width = w, height = h, layer = activeLayerId(),
            )
            switchToLassoTemporarily()
            commitPageEdit(before, before.copy(images = before.images + item))
            enterSelection(Selection(images = setOf(item.id)))
        }
    }

    private fun applyCustomBackground(uri: Uri) {
        lifecycleScope.launch {
            val imported = runCatching {
                withContext(Dispatchers.IO) { ImageImporter.importBackground(this@EditorActivity, uri, repo, note.id) }
            }.getOrElse {
                showStatus("设置底图失败：${it.message}")
                return@launch
            }
            applyPageSettings(pendingBackgroundAll) { it.copy(backgroundImage = imported.path) }
            showStatus("已设置自定义底图")
        }
    }

    fun applyPageSettings(allPages: Boolean, targetPageId: String? = null, change: (Page) -> Page) {
        syncCurrentPageFromCanvas()
        note = note.copy(
            pages = note.pages.mapIndexed { i, p ->
                val match = when {
                    targetPageId != null -> p.id == targetPageId
                    allPages -> true
                    else -> i == currentPageIndex
                }
                if (match) change(p) else p
            },
            updatedAt = System.currentTimeMillis(),
        )
        saveNow()
        val cur = note.pages[currentPageIndex]
        inkCanvas.updatePage(cur)
        flushCanvasRegion(null, fullGc = true)
        updatePageIndicator()
        applyPenInputStyle()
        updateExcludeRects()
    }

    fun toggleRuler() {
        if (inkCanvas.getRuler() != null) {
            inkCanvas.setRuler(null)
            flushCanvasRegion(null)
            return
        }
        val vp = inkCanvas.viewport
        val p = currentPage()
        val ruler = Ruler(
            cx = vp.toPageX(vp.viewW / 2f), cy = vp.toPageY(vp.viewH / 2f),
            length = p.width * 0.8f, width = p.width * 0.07f,
        )
        inkCanvas.setRuler(ruler)
        flushCanvasRegion(null)
        showStatus("贴尺边书写自动拉直；单指拖动，双指旋转")
    }

    fun toggleRecording() {
        if (RecordingSession.active != null) {
            stopRecording()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        } else {
            requestMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startRecording() {
        try {
            RecordingSession.start(this, note.id, note.title, note.pages.getOrNull(currentPageIndex)?.id)
        } catch (e: Exception) {
            showStatus("无法开始录音：${e.message}")
            return
        }
        showStatus("已开始后台录音")
        updateRecordingBar()
    }

    fun stopRecording() {
        val (active, rec) = RecordingSession.stop(this) ?: return
        updateRecordingBar()
        when {
            rec == null -> showStatus("录音太短，已取消")
            active.noteId == note.id -> showStatus("已保存录音 ${formatDuration(rec.durationMs)}")
            else -> showStatus("录音已保存至「${active.noteTitle}」")
        }
    }

    fun deleteRecording(id: String, relPath: String) {
        repo.assetFile(note.id, relPath).delete()
        note = note.copy(recordings = note.recordings.filterNot { it.id == id }, updatedAt = System.currentTimeMillis())
        saveNow()
    }

    private fun updateRecordingBar() {
        val recording = RecordingSession.active != null
        handler.removeCallbacks(recordTicker)
        layoutRecordingBar.visibility = if (recording) View.VISIBLE else View.GONE
        if (recording) handler.post(recordTicker)
        updateExcludeRects()
    }

    fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    // endregion

    // region 翻页与页面编排

    private fun migrateLegacyCoords() {
        if (!LegacyCoords.needsMigration(note)) return
        val oldH = inkCanvas.height + (51 * resources.displayMetrics.density).roundToInt()
        note = LegacyCoords.migrate(note, inkCanvas.width, oldH)
        saveNow()
    }

    private fun loadPage(index: Int) {
        if (index !in note.pages.indices) return
        if (index != currentPageIndex) autoRecognize(currentPageIndex)
        exitSelection()
        pendingPenUpDirtyRect = null
        currentPageIndex = index
        if (note.lastPageIndex != index) {
            note = note.copy(lastPageIndex = index)
            saveNow()
        }

        val canUndo = histories[note.pages[index].id]?.canUndo == true
        val fitted = if (canUndo) note else PageOps.fitEmptyPageToCanvas(note, index, inkCanvas.width, inkCanvas.height)
        if (fitted !== note) {
            note = fitted
            saveNow()
        }
        val page = note.pages[index]
        inkCanvas.setPage(page)

        // 若旧笔记存有粉笔白墨水，回到墨水屏纯白纸面时自动归位为墨黑
        if (tools.penColor.equals(PenPresets.WHITE.hex, ignoreCase = true)) {
            tools = tools.copy(penColor = PenPresets.BLACK.hex)
            applyTools(refreshUi = true)
        } else {
            applyPenInputStyle()
        }
        updatePageIndicator()
        updateUndoRedo()
        updateZoomLabel()
        updateExcludeRects()

        val renderer = pdfRenderer
        if (renderer != null) {
            inkCanvas.post {
                val targetW = if (inkCanvas.width > 0) inkCanvas.width else page.width
                val targetH = (targetW.toLong() * page.height / page.width).toInt()
                lifecycleScope.launch(Dispatchers.IO) {
                    val bitmap = renderer.renderPage(index, targetW, targetH)
                    withContext(Dispatchers.Main) {
                        if (currentPageIndex == index) {
                            inkCanvas.setBackgroundBitmap(bitmap)
                            flushCanvasRegion(null)
                        }
                    }
                }
            }
        } else {
            inkCanvas.setBackgroundBitmap(null)
        }
    }

    fun goToPage(index: Int) {
        if (index == currentPageIndex || index !in note.pages.indices) return
        syncCurrentPageFromCanvas()
        loadPage(index)
        note = note.copy(lastPageIndex = index)
        saveNow()
        val input = penInput
        if (input != null && input.isHardwareBypass) {
            input.setRenderEnabled(false)
            inkCanvas.doAfterNextDraw {
                EinkRefresher.onPageTurned(inkCanvas, app.fullRefreshEvery)
                input.setRenderEnabled(shouldRenderRaw())
            }
        } else {
            inkCanvas.doAfterNextDraw { EinkRefresher.onPageTurned(inkCanvas, app.fullRefreshEvery) }
        }
    }

    private fun prevPage() {
        if (currentPageIndex > 0) goToPage(currentPageIndex - 1)
    }

    private fun nextPage(appendAtEnd: Boolean) {
        if (currentPageIndex < note.pages.lastIndex) {
            goToPage(currentPageIndex + 1)
        } else if (appendAtEnd && PageOps.canEditStructure(note)) {
            insertPageAfter(currentPageIndex)
        }
    }

    private fun updatePageIndicator() {
        val last = note.pages.lastIndex
        tvPageIndicator.text = "${currentPageIndex + 1} / ${note.pages.size}"
        val canPrev = currentPageIndex > 0
        val canNext = currentPageIndex < last || PageOps.canEditStructure(note)
        btnPrevPage.isEnabled = canPrev
        btnPrevPage.alpha = if (canPrev) 1f else 0.3f
        btnNextPage.isEnabled = canNext
        btnNextPage.alpha = if (canNext) 1f else 0.3f
        updateBookmarkIndicator()
        refreshPageStrip()
    }

    private fun updateBookmarkIndicator() {
        val bookmarked = !note.pages.getOrNull(currentPageIndex)?.bookmark.isNullOrBlank()
        barController.updateBookmarkState(bookmarked)
    }

    fun isPageStripVisible(): Boolean = barController.isPageStripVisible

    fun togglePageStrip() = setPageStripVisible(!barController.isPageStripVisible)

    fun setPageStripVisible(visible: Boolean) {
        barController.setPageStripVisible(visible)
        if (visible) refreshPageStrip()
        updateExcludeRects()
    }

    fun refreshPageStrip() {
        if (!::pageStripAdapter.isInitialized) return
        pageStripAdapter.submit(note.pages, currentPageIndex)
        if (currentPageIndex in note.pages.indices) {
            rvPageStrip.scrollToPosition(currentPageIndex)
        }
    }

    private fun toggleCurrentPageBookmark() {
        val page = currentPage()
        if (!page.bookmark.isNullOrBlank()) {
            syncCurrentPageFromCanvas()
            val list = note.pages.toMutableList()
            list[currentPageIndex] = list[currentPageIndex].copy(bookmark = null)
            note = note.copy(pages = list, updatedAt = System.currentTimeMillis())
            saveNow()
            inkCanvas.updatePage(list[currentPageIndex])
            updateBookmarkIndicator()
            refreshPageStrip()
            showStatus("已取消本页书签")
        } else {
            val candidate = (page.texts.firstOrNull { it.text.isNotBlank() }?.text
                ?: page.recognizedText)
                ?.lineSequence()
                ?.map { it.trim() }
                ?.firstOrNull { it.isNotEmpty() }
                ?.take(16)
                ?: "第 ${currentPageIndex + 1} 页"
            syncCurrentPageFromCanvas()
            val list = note.pages.toMutableList()
            list[currentPageIndex] = list[currentPageIndex].copy(bookmark = candidate)
            note = note.copy(pages = list, updatedAt = System.currentTimeMillis())
            saveNow()
            inkCanvas.updatePage(list[currentPageIndex])
            updateBookmarkIndicator()
            refreshPageStrip()
            showStatus("已添加本页书签")
        }
    }

    fun updatePageBookmark(pageIndex: Int, newBookmark: String?) {
        if (pageIndex !in note.pages.indices) return
        syncCurrentPageFromCanvas()
        val clean = newBookmark?.trim()?.ifEmpty { null }
        val list = note.pages.toMutableList()
        val existing = list[pageIndex]
        if (existing.bookmark == clean) return
        list[pageIndex] = existing.copy(bookmark = clean)
        note = note.copy(pages = list, updatedAt = System.currentTimeMillis())
        saveNow()
        if (pageIndex == currentPageIndex) {
            inkCanvas.updatePage(list[pageIndex])
            updateBookmarkIndicator()
        }
        refreshPageStrip()
        showStatus(if (clean != null) "已保存书签：$clean" else "已取消本页书签")
    }

    fun defaultInsertPoint(): Pair<Float, Float> {
        val vp = inkCanvas.viewport
        val page = currentPage()
        val x = vp.toPageX(vp.viewW * 0.14f).coerceIn(48f, (page.width - 220f).coerceAtLeast(48f))
        val y = vp.toPageY(vp.viewH * 0.30f).coerceIn(60f, (page.height - 120f).coerceAtLeast(60f))
        return x to y
    }

    fun insertQuickStamp(text: String, color: String, pageX: Float? = null, pageY: Float? = null) {
        val clean = text.trimEnd()
        if (clean.isBlank()) return
        val (defX, defY) = defaultInsertPoint()
        val x = pageX ?: defX
        val y = pageY ?: defY
        val before = currentPage()
        val box = TextBox(
            x = x,
            y = y,
            text = clean,
            size = tools.textSize,
            color = color,
            layer = activeLayerId(),
        )
        commitPageEdit(before, before.copy(texts = before.texts + box))
        showStatus("已插入：$clean")
    }

    fun jumpToPage(index: Int) {
        if (index !in note.pages.indices) return
        if (index == currentPageIndex) {
            showStatus("已在第 ${index + 1} 页")
            return
        }
        goToPage(index)
    }

    fun switchToNote(noteId: String, pageIndex: Int = -1) {
        if (noteId == note.id) return
        syncCurrentPageFromCanvas()
        note = note.copy(lastPageIndex = currentPageIndex)
        saveNow()
        repo.flush()
        start(this, noteId, pageIndex)
        finish()
    }

    fun createAndSwitchToQuickNote() {
        syncCurrentPageFromCanvas()
        note = note.copy(lastPageIndex = currentPageIndex)
        saveNow()
        repo.flush()
        val title = "速记 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
        val created = repo.create(
            title = title,
            folder = Note.DEFAULT_FOLDER,
            pageWidth = 1404,
            pageHeight = 1872,
            template = PageTemplate.RULED,
        )
        start(this, created.id, 0)
        finish()
    }

    private fun updateTitleView() {
        tvNoteTitle.text = buildString {
            if (note.isPdf) append("[PDF] ")
            append(note.title)
        }
    }

    private fun updateZoomLabel() {
        val vp = inkCanvas.viewport
        tvZoom.visibility = if (vp.isZoomed) View.VISIBLE else View.GONE
        tvZoom.text = "${(vp.zoom * 100).roundToInt()}% · 点按切档 / 长按复位"
        updateExcludeRects()
    }

    fun insertPageAfterCurrent() = insertPageAfter(currentPageIndex)
    fun insertPageAtEnd() = insertPageAfter(note.pages.lastIndex)
    fun duplicateCurrentPage() = duplicatePage(currentPageIndex)
    fun confirmDeleteCurrentPage() = confirmDeletePage(currentPageIndex)

    fun insertPageAfter(index: Int) {
        syncCurrentPageFromCanvas()
        val updated = PageOps.insertBlankAfter(note, index)
        if (updated === note) return
        note = updated
        saveNow()
        loadPage(index + 1)
        flushCanvasRegion(null)
    }

    fun duplicatePage(index: Int) {
        syncCurrentPageFromCanvas()
        val updated = PageOps.duplicate(note, index)
        if (updated === note) return
        note = updated
        saveNow()
        loadPage(index + 1)
        flushCanvasRegion(null)
        showStatus("已复制为第 ${index + 2} 页")
    }

    fun movePage(from: Int, to: Int) {
        syncCurrentPageFromCanvas()
        val updated = PageOps.move(note, from, to)
        if (updated === note) return
        note = updated
        val cur = currentPageIndex
        currentPageIndex = when {
            cur == from -> to
            from < cur && to >= cur -> cur - 1
            from > cur && to <= cur -> cur + 1
            else -> cur
        }
        saveNow()
        updatePageIndicator()
    }

    fun toggleCurrentPageOrientation() {
        syncCurrentPageFromCanvas()
        note = PageOps.toggleOrientation(note, currentPageIndex)
        saveNow()
        loadPage(currentPageIndex)
        flushCanvasRegion(null, fullGc = true)
    }

    fun extendCurrentPageDown() {
        syncCurrentPageFromCanvas()
        val updated = PageOps.extendDown(note, currentPageIndex)
        if (updated === note) showStatus("已达最大页长")
        else applyPageSettings(false) { updated.pages[currentPageIndex] }
    }

    fun confirmDeletePage(index: Int, onDone: () -> Unit = {}) {
        if (note.pages.size <= 1) {
            showStatus("笔记至少保留一页")
            return
        }
        presentModal(
            AlertDialog.Builder(this)
                .setTitle("删除第 ${index + 1} 页？")
                .setMessage("该页内容将被删除，此操作不可撤销。")
                .setPositiveButton("删除") { _, _ ->
                    syncCurrentPageFromCanvas()
                    val removedId = note.pages[index].id
                    note = PageOps.delete(note, index)
                    histories.remove(removedId)
                    val target = if (index < currentPageIndex) currentPageIndex - 1 else currentPageIndex.coerceAtMost(note.pages.lastIndex)
                    saveNow()
                    currentPageIndex = target
                    loadPage(target)
                    flushCanvasRegion(null)
                    onDone()
                }
                .setNegativeButton("取消", null)
        )
    }

    // endregion

    // region 模态弹窗包装、识别、保存、导出

    /**
     * 展示对话框期间暂时关闭底层硬件直绘拦截，使电磁笔可正常点选弹窗内按钮；关闭后立即恢复。
     */
    fun presentModal(builder: AlertDialog.Builder): AlertDialog {
        overlayDepth++
        refreshPenEnabled()
        builder.setOnDismissListener {
            overlayDepth = (overlayDepth - 1).coerceAtLeast(0)
            inkCanvas.doAfterNextDraw {
                EinkRefresher.refreshCanvasPartial(inkCanvas)
                refreshPenEnabled()
            }
            inkCanvas.invalidate()
        }
        return builder.show()
    }

    private fun refreshPenEnabled() {
        val active = resumed && windowFocused && overlayDepth == 0 && selection.isEmpty
        penInput?.setEnabled(active)
        if (active) {
            penInput?.setRenderEnabled(shouldRenderRaw())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (windowFocused == hasFocus) return
        windowFocused = hasFocus
        refreshPenEnabled()
    }

    /**
     * 统一使用画布局部坐标系计算书写区域与排除区域，交由 [PenInput.updateRegion] 原子提交。
     */
    private fun updateExcludeRects() {
        inkCanvas.post {
            val input = penInput ?: return@post
            val origin = IntArray(2).also { inkCanvas.getLocationOnScreen(it) }
            val rects = listOf(layoutSelectionBar, layoutRecordingBar, tvZoom, barController.btnExitZen, tvStatusBanner)
                .filter { it.visibility == View.VISIBLE && it.width > 0 }
                .map { v ->
                    val loc = IntArray(2).also { v.getLocationOnScreen(it) }
                    val l = loc[0] - origin[0]
                    val t = loc[1] - origin[1]
                    Rect(l, t, l + v.width, t + v.height)
                }
                .toMutableList()

            inkCanvas.getMinimapViewRect()?.let { rects.add(it) }

            val limit = inkCanvas.visiblePageRect()
            val region = limit to rects
            if (region == lastPenRegion) return@post
            lastPenRegion = region
            if (!limit.isEmpty) {
                input.updateRegion(limit, rects)
            }
        }
    }

    private fun syncCurrentPageFromCanvas() {
        val canvasPage = inkCanvas.getPage() ?: return
        if (currentPageIndex !in note.pages.indices) return
        val list = note.pages.toMutableList()
        list[currentPageIndex] = list[currentPageIndex].copy(
            height = canvasPage.height,
            strokes = canvasPage.strokes,
            texts = canvasPage.texts,
            images = canvasPage.images,
            tapes = canvasPage.tapes,
            layers = canvasPage.layers,
        )
        note = note.copy(pages = list, lastPageIndex = currentPageIndex, updatedAt = System.currentTimeMillis())
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saveRunnable)
        handler.postDelayed(saveRunnable, SAVE_DELAY_MS)
    }

    private fun saveNow() {
        handler.removeCallbacks(saveRunnable)
        repo.saveAsync(note)
        NoteThumbnailCache.invalidateAndRenderAsync(this, note)
    }

    fun saveMetadata(newTitle: String, newFolder: String, newTags: List<String>) {
        syncCurrentPageFromCanvas()
        note = note.copy(title = newTitle, folder = newFolder, tags = newTags, updatedAt = System.currentTimeMillis())
        saveNow()
        updateTitleView()
    }

    fun saveUserMarkdown(raw: String) {
        syncCurrentPageFromCanvas()
        val cleaned = raw.trim().ifEmpty { null }
        if (cleaned != note.userMarkdown) {
            note = note.copy(userMarkdown = cleaned, updatedAt = System.currentTimeMillis())
            saveNow()
            showStatus("已保存备注，下次同步将推送至 Obsidian")
        }
    }

    private fun autoRecognize(pageIndex: Int) {
        if (!app.autoRecognize) return
        val p = note.pages.getOrNull(pageIndex) ?: return
        if (p.strokes.none { it.pen != PenType.HIGHLIGHTER }) return
        val hash = p.inkHash()
        if (p.recognizedHash == hash) return
        lifecycleScope.launch {
            val rec = app.recognizer
            if (!rec.isModelDownloaded()) return@launch
            val text = rec.recognize(p).getOrNull() ?: return@launch
            val idx = note.pages.indexOfFirst { it.id == p.id }
            if (idx < 0 || note.pages[idx].inkHash() != hash) return@launch
            val list = note.pages.toMutableList()
            list[idx] = list[idx].copy(recognizedText = text, recognizedHash = hash)
            note = note.copy(pages = list, updatedAt = System.currentTimeMillis())
            saveNow()
        }
    }

    fun recognizeCurrentPageInline(onResult: (String) -> Unit) {
        syncCurrentPageFromCanvas()
        val page = note.pages[currentPageIndex]
        if (page.strokes.isEmpty()) {
            onResult("")
            showStatus("当前页暂无手写笔画")
            return
        }
        val pageId = page.id
        lifecycleScope.launch {
            val result = app.recognizer.recognize(page)
            if (result.isSuccess) {
                val text = result.getOrNull().orEmpty().trim()
                val idx = note.pages.indexOfFirst { it.id == pageId }
                if (idx >= 0) {
                    val list = note.pages.toMutableList()
                    list[idx] = list[idx].copy(recognizedText = text, recognizedHash = page.inkHash())
                    note = note.copy(pages = list, updatedAt = System.currentTimeMillis())
                    saveNow()
                }
                onResult(text)
            } else {
                val err = result.exceptionOrNull()?.message ?: "识别失败"
                onResult("识别失败：$err")
            }
        }
    }

    fun shareExport(pdf: Boolean) {
        syncCurrentPageFromCanvas()
        saveNow()
        showStatus(if (pdf) "正在导出整本 PDF…" else "正在导出本页图片…")
        val snapshot = note
        val index = currentPageIndex
        lifecycleScope.launch {
            val file = runCatching {
                withContext(Dispatchers.IO) {
                    val dir = NoteExporter.exportDir(this@EditorActivity)
                    if (pdf) {
                        File(dir, NoteExporter.fileName(snapshot, ".pdf")).also {
                            NoteExporter.exportPdf(snapshot, assets, pdfRenderer, it)
                        }
                    } else {
                        File(dir, NoteExporter.fileName(snapshot, "-p${index + 1}.png")).also {
                            NoteExporter.exportPng(snapshot, index, assets, pdfRenderer, it)
                        }
                    }
                }
            }.getOrElse {
                showStatus("导出失败：${it.message}")
                return@launch
            }
            runCatching { NoteExporter.share(this@EditorActivity, file, if (pdf) "application/pdf" else "image/png") }
                .onFailure { showStatus("无法调起分享：${it.message}") }
        }
    }

    /**
     * 墨水屏无动画高对比提示横幅（避免系统 Toast 半透明渐变留下灰影）。
     */
    fun showStatus(msg: String) {
        handler.removeCallbacks(hideStatusRunnable)
        tvStatusBanner.text = msg
        tvStatusBanner.visibility = View.VISIBLE
        updateExcludeRects()
        EinkRefresher.refreshUiControl(tvStatusBanner)
        handler.postDelayed(hideStatusRunnable, 1700L)
    }

    // endregion

    // region 实体键与生命周期

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val volumePaging = app.volumeKeyPaging
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> { nextPage(appendAtEnd = false); return true }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT -> { prevPage(); return true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (volumePaging) { nextPage(appendAtEnd = false); return true }
            KeyEvent.KEYCODE_VOLUME_UP -> if (volumePaging) { prevPage(); return true }
            KeyEvent.KEYCODE_Z -> if (event.isCtrlPressed) {
                if (event.isShiftPressed) redo() else undo()
                return true
            }
            KeyEvent.KEYCODE_Y -> if (event.isCtrlPressed) { redo(); return true }
            KeyEvent.KEYCODE_V -> if (event.isCtrlPressed) { clipboardPaste(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (app.volumeKeyPaging && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        refreshPenEnabled()
        if (::note.isInitialized) updateRecordingBar()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        refreshPenEnabled()
        if (::note.isInitialized) {
            handler.removeCallbacks(recordTicker)
            player.stop()
            syncCurrentPageFromCanvas()
            note = note.copy(lastPageIndex = currentPageIndex)
            saveNow()
            repo.flush()
            autoRecognize(currentPageIndex)
            if (isFinishing) app.requestAutoSync()
        }
        app.saveToolState(tools)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        RecordingSession.removeListener(recordingListener)
        penInput?.detach()
        penInput = null
        pdfRenderer?.close()
        pdfRenderer = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::barController.isInitialized && barController.isZenMode) {
            barController.exitZenMode(tools.dockPosition)
            return
        }
        super.onBackPressed()
    }

    companion object {
        private const val EXTRA_NOTE_ID = "extra_note_id"
        private const val EXTRA_PAGE_INDEX = "extra_page_index"
        private const val SAVE_DELAY_MS = 1500L
        private const val GUIDE_COLOR = "#4B5563"

        fun start(context: Context, noteId: String, pageIndex: Int = -1) {
            context.startActivity(intent(context, noteId, pageIndex))
        }

        fun intent(context: Context, noteId: String, pageIndex: Int = -1): Intent =
            Intent(context, EditorActivity::class.java).apply {
                putExtra(EXTRA_NOTE_ID, noteId)
                if (pageIndex >= 0) putExtra(EXTRA_PAGE_INDEX, pageIndex)
            }
    }
}
