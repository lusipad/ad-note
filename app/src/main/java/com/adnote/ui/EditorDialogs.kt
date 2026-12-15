package com.adnote.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.adnote.R
import com.adnote.model.DockPosition
import com.adnote.model.EraserMode
import com.adnote.model.EraserSizes
import com.adnote.model.InNoteSearch
import com.adnote.model.Layer
import com.adnote.model.Note
import com.adnote.model.NoteStamps
import com.adnote.model.PageOps
import com.adnote.model.PenPresets
import com.adnote.model.PenType
import com.adnote.model.PinLock
import com.adnote.model.TextBox
import com.adnote.model.Tool
import com.adnote.storage.NoteSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * 编辑器全部墨水屏高对比无动画浮层面板（2.0 零滑杆·大按钮版）。
 *
 * - 用双列 44dp 大按钮网格面板替代狭小拥挤的系统滚动菜单；
 * - 画笔粗细与橡皮尺寸全面改为离散档位点选，彻底消灭拖动滑杆引发的墨水屏连环闪烁；
 * - 整合「本页手写识别结果 + Obsidian 双向正文备注」为单一清爽抽屉，不再挤压手写画布宽度。
 */
class EditorDialogs(private val host: EditorActivity) {

    private val density get() = host.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density).toInt()

    /**
     * 打开双列大按钮工具与页面命令面板（替代旧版 17 项拥挤 PopupMenu）。
     */
    fun showCommandSheet() {
        val note = host.currentNote()
        val tools = host.currentTools()
        val canEditStruct = PageOps.canEditStructure(note)
        val hasRuler = host.hasRulerOnCanvas()
        val recording = RecordingSession.active != null

        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(14f), dp(18f), dp(10f))
        }

        var dialog: AlertDialog? = null

        fun addSection(title: String, items: List<Pair<String, () -> Unit>>) {
            if (items.isEmpty()) return
            root.addView(TextView(host).apply {
                text = title
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(host.getColor(R.color.text_tertiary))
                setPadding(0, dp(8f), 0, dp(6f))
            })
            items.chunked(2).forEach { pair ->
                val row = LinearLayout(host).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6f) }
                }
                pair.forEachIndexed { idx, (label, action) ->
                    val btn = Button(host).apply {
                        text = label
                        textSize = 13f
                        isAllCaps = false
                        stateListAnimator = null
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(host.getColor(R.color.text_primary))
                        setBackgroundResource(R.drawable.bg_button_secondary)
                        layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f).apply {
                            if (idx == 0 && pair.size == 2) marginEnd = dp(8f)
                        }
                        setOnClickListener {
                            dialog?.dismiss()
                            action()
                        }
                    }
                    row.addView(btn)
                }
                if (pair.size == 1) {
                    row.addView(View(host), LinearLayout.LayoutParams(0, dp(42f), 1f).apply { marginStart = dp(8f) })
                }
                root.addView(row)
            }
        }

        val creationItems = buildList {
            val spaceActive = if (tools.tool == Tool.SPACE) " (当前)" else ""
            val shapeActive = if (tools.tool == Tool.SHAPE) " (当前)" else ""
            val textActive = if (tools.tool == Tool.TEXT) " (当前)" else ""
            add("插入/收缩空间$spaceActive" to {
                host.selectTool(Tool.SPACE)
                host.showStatus("上下拖动页面任意位置以插入或收缩垂直空间")
            })
            add("插入标记与时间戳" to { showQuickStampDialog() })
            add("几何形状笔$shapeActive" to { host.selectTool(Tool.SHAPE) })
            add("添加文字框$textActive" to { host.selectTool(Tool.TEXT); host.showStatus("点按页面任意位置输入文字") })
            add((if (hasRuler) "关闭标尺辅助" else "开启标尺辅助") to { host.toggleRuler() })
            add("插入图片" to { host.launchPickImage() })
            add("图层管理 (${host.currentPage().layers.size})" to { showLayersDialog() })
            val recLabel = when {
                recording -> "停止当前录音"
                note.recordings.isNotEmpty() -> "录音与回放 (${note.recordings.size})"
                else -> "开始后台录音"
            }
            add(recLabel to {
                if (recording) host.stopRecording()
                else if (note.recordings.isNotEmpty()) showRecordingsDialog()
                else host.toggleRecording()
            })
            if (!recording && note.recordings.isNotEmpty()) {
                add("新建一段录音" to { host.toggleRecording() })
            }
            if (AdNoteApp.instance.clipboard != null) {
                add("粘贴剪贴板内容" to { host.clipboardPaste() })
            }
        }

        val knowledgeItems = listOf(
            "笔记内搜字与标记" to { showInNoteSearchDialog() },
            "识别手写与备注" to { showRecognitionAndNotesSheet() },
            "页面概览与书签" to { showPageOverview() },
            (if (host.isPageStripVisible()) "收起页面导航条" else "展开页面导航条") to { host.togglePageStrip() },
        )

        val pageItems = buildList {
            if (!note.isPdf) add("底纹与纸张" to { showPageTemplateDialog() })
            if (canEditStruct) {
                add("在后插入新页" to { host.insertPageAfterCurrent() })
                add("复制当前页" to { host.duplicateCurrentPage() })
                add("本页横竖切换" to { host.toggleCurrentPageOrientation() })
                add("向下延长长页" to { host.extendCurrentPageDown() })
                if (note.pages.size > 1) add("删除当前页" to { host.confirmDeleteCurrentPage() })
            }
            add("清空本页内容" to { host.confirmClearPage() })
        }

        val viewExportItems = listOf(
            "切换最近笔记" to { showQuickNoteSwitcher() },
            "全屏沉浸模式" to { host.enterZenMode() },
            "笔栏位置 (${tools.dockPosition.displayName})" to { showDockPositionDialog() },
            "导出整本 PDF" to { host.shareExport(pdf = true) },
            "分享本页图片" to { host.shareExport(pdf = false) },
            "笔记标题与标签" to { showEditMetadataDialog() },
        )

        addSection("书写与辅助工具", creationItems)
        addSection("搜索、识别与页面目录", knowledgeItems)
        addSection("纸张与页面编排", pageItems)
        addSection("笔记切换、视图与导出", viewExportItems)

        val scroll = ScrollView(host).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(root)
        }

        dialog = host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("工具箱与页面操作")
                .setView(scroll)
                .setNegativeButton("关闭", null)
        )
    }

    /**
     * OneNote 风格笔记快速切换面板：顶部快捷编辑/速记 + 最近与星标笔记列表（尊重 PIN 锁）。
     */
    fun showQuickNoteSwitcher() {
        val currentId = host.currentNote().id
        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(12f), dp(18f), dp(8f))
        }

        var dialog: AlertDialog? = null

        val actionBar = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12f) }
        }
        fun topActionBtn(label: String, isLast: Boolean, onClick: () -> Unit): Button = Button(host).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            stateListAnimator = null
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(host.getColor(R.color.text_primary))
            setBackgroundResource(R.drawable.bg_button_secondary)
            layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f).apply {
                if (!isLast) marginEnd = dp(8f)
            }
            setOnClickListener {
                dialog?.dismiss()
                onClick()
            }
        }
        actionBar.addView(topActionBtn("编辑标题与标签", isLast = false) { showEditMetadataDialog() })
        actionBar.addView(topActionBtn("⚡ 新建速记", isLast = true) { host.createAndSwitchToQuickNote() })
        root.addView(actionBar)

        root.addView(TextView(host).apply {
            text = "星标与最近笔记"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(host.getColor(R.color.text_tertiary))
            setPadding(0, 0, 0, dp(6f))
        })

        val listContainer = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
        }
        listContainer.addView(TextView(host).apply {
            text = "正在加载最近笔记…"
            textSize = 13f
            setTextColor(host.getColor(R.color.text_tertiary))
            setPadding(0, dp(10f), 0, dp(10f))
        })
        root.addView(listContainer)

        val scroll = ScrollView(host).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(root)
        }

        dialog = host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("快速切换笔记")
                .setView(scroll)
                .setNegativeButton("关闭", null)
        )

        host.lifecycleScope.launch {
            val summaries = withContext(Dispatchers.IO) {
                AdNoteApp.instance.repository.summaries()
                    .sortedWith(compareByDescending<NoteSummary> { it.isStarred }.thenByDescending { it.updatedAt })
                    .take(12)
            }
            if (dialog?.isShowing != true) return@launch
            listContainer.removeAllViews()
            if (summaries.isEmpty()) {
                listContainer.addView(TextView(host).apply {
                    text = "暂无其他笔记"
                    textSize = 13f
                    setTextColor(host.getColor(R.color.text_tertiary))
                    setPadding(0, dp(12f), 0, dp(12f))
                })
                return@launch
            }
            val nowMs = System.currentTimeMillis()
            summaries.forEach { summary ->
                val isCurrent = summary.id == currentId
                val item = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(if (isCurrent) R.drawable.bg_page_thumb else R.drawable.bg_button_secondary)
                    setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6f) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog?.dismiss()
                        if (isCurrent) return@setOnClickListener
                        if (summary.isLocked) {
                            askPin("输入 PIN 打开「${summary.title}」") { pin ->
                                if (PinLock.verify(pin, summary.lockHash)) {
                                    host.switchToNote(summary.id, summary.lastPageIndex)
                                } else {
                                    host.showStatus("PIN 不正确")
                                }
                            }
                        } else {
                            host.switchToNote(summary.id, summary.lastPageIndex)
                        }
                    }
                }

                val titleRow = LinearLayout(host).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val prefix = buildString {
                    if (summary.isStarred) append("★ ")
                    if (summary.isLocked) append("[锁] ")
                    if (summary.isPdf) append("[PDF] ")
                }
                titleRow.addView(TextView(host).apply {
                    text = "$prefix${summary.title}"
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(host.getColor(R.color.text_primary))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                if (isCurrent) {
                    titleRow.addView(TextView(host).apply {
                        text = "当前"
                        textSize = 11f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(host.getColor(R.color.white))
                        setBackgroundResource(R.drawable.bg_chip_selected)
                        setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(8f) })
                }
                item.addView(titleRow)

                item.addView(TextView(host).apply {
                    text = "${summary.folder} · ${summary.pageCount} 页 · ${TimeFormatter.formatRelative(summary.updatedAt, nowMs)}"
                    textSize = 12f
                    setTextColor(host.getColor(R.color.text_tertiary))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3f), 0, 0)
                })
                listContainer.addView(item)
            }
        }
    }

    /**
     * OneNote 风格笔记内搜索与标记汇总（双分栏：全文搜字 / 待办与标记）。
     */
    fun showInNoteSearchDialog() {
        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(12f), dp(18f), dp(8f))
        }

        var dialog: AlertDialog? = null

        val tabBar = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.bg_button_secondary)
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(40f),
            ).apply { bottomMargin = dp(10f) }
        }
        val btnTabSearch = Button(host).apply {
            text = "全文搜字"
            textSize = 13f
            isAllCaps = false
            stateListAnimator = null
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val btnTabTags = Button(host).apply {
            text = "待办与标记"
            textSize = 13f
            isAllCaps = false
            stateListAnimator = null
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        tabBar.addView(btnTabSearch)
        tabBar.addView(btnTabTags)
        root.addView(tabBar)

        val etQuery = EditText(host).apply {
            hint = "搜索文字框、手写识别、书签或 Obsidian 备注…"
            textSize = 14f
            isSingleLine = true
            setTextColor(host.getColor(R.color.text_primary))
            setBackgroundResource(R.drawable.bg_page_thumb)
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8f) }
        }
        root.addView(etQuery)

        val tvSummary = TextView(host).apply {
            textSize = 12f
            setTextColor(host.getColor(R.color.text_tertiary))
            setPadding(0, 0, 0, dp(6f))
        }
        root.addView(tvSummary)

        val resultsContainer = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(host).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(resultsContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(320f),
            )
        }
        root.addView(scroll)

        var showingTags = false

        fun addResultRow(header: String, body: String, onClick: () -> Unit) {
            val card = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_button_secondary)
                setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6f) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog?.dismiss()
                    onClick()
                }
            }
            card.addView(TextView(host).apply {
                text = header
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(host.getColor(R.color.text_tertiary))
            })
            card.addView(TextView(host).apply {
                text = body
                textSize = 13f
                setTextColor(host.getColor(R.color.text_primary))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3f), 0, 0)
            })
            resultsContainer.addView(card)
        }

        fun renderSearchResults(query: String) {
            resultsContainer.removeAllViews()
            val trimmed = query.trim()
            if (trimmed.isEmpty()) {
                tvSummary.text = "输入关键词在整本笔记中快速定位"
                return
            }
            val matches = InNoteSearch.search(host.currentNote(), trimmed)
            if (matches.isEmpty()) {
                tvSummary.text = "未找到包含「$trimmed」的内容"
                return
            }
            tvSummary.text = "共找到 ${matches.size} 处匹配（点按跳转）"
            matches.forEach { m ->
                val header = if (m.pageIndex >= 0) {
                    "第 ${m.pageIndex + 1} 页 · ${m.source.label}"
                } else {
                    m.source.label
                }
                addResultRow(header, m.snippet) {
                    if (m.pageIndex >= 0) host.jumpToPage(m.pageIndex)
                    else showRecognitionAndNotesSheet()
                }
            }
        }

        fun renderTagSummary() {
            resultsContainer.removeAllViews()
            val tags = InNoteSearch.findTags(host.currentNote())
            if (tags.isEmpty()) {
                tvSummary.text = "本笔记暂无待办或标记"
                resultsContainer.addView(TextView(host).apply {
                    text = "可在工具箱「插入标记与时间戳」中插入 ☐ 待办、★ 重点、? 疑问、! 结论或 ◆ 灵感标记。"
                    textSize = 13f
                    setTextColor(host.getColor(R.color.text_secondary))
                    setPadding(0, dp(8f), 0, dp(12f))
                })
                resultsContainer.addView(Button(host).apply {
                    text = "＋ 插入标记与时间戳"
                    textSize = 13f
                    isAllCaps = false
                    stateListAnimator = null
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(host.getColor(R.color.text_primary))
                    setBackgroundResource(R.drawable.bg_button_secondary)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        dp(40f),
                    )
                    setPadding(dp(14f), 0, dp(14f), 0)
                    setOnClickListener {
                        dialog?.dismiss()
                        showQuickStampDialog()
                    }
                })
                return
            }
            tvSummary.text = "共汇集 ${tags.size} 条待办与标记（点按跳转到对应页）"
            tags.forEach { entry ->
                val location = if (entry.pageIndex >= 0) "第 ${entry.pageIndex + 1} 页" else "Obsidian 备注"
                addResultRow(
                    "${entry.tagIcon} ${entry.tagLabel} · $location",
                    entry.text,
                ) {
                    if (entry.pageIndex >= 0) host.jumpToPage(entry.pageIndex)
                    else showRecognitionAndNotesSheet()
                }
            }
        }

        fun setTab(tagsMode: Boolean) {
            showingTags = tagsMode
            if (tagsMode) {
                btnTabTags.setBackgroundResource(R.drawable.bg_chip_selected)
                btnTabTags.setTextColor(host.getColor(R.color.white))
                btnTabSearch.setBackgroundResource(android.R.color.transparent)
                btnTabSearch.setTextColor(host.getColor(R.color.text_primary))
                etQuery.visibility = View.GONE
                renderTagSummary()
            } else {
                btnTabSearch.setBackgroundResource(R.drawable.bg_chip_selected)
                btnTabSearch.setTextColor(host.getColor(R.color.white))
                btnTabTags.setBackgroundResource(android.R.color.transparent)
                btnTabTags.setTextColor(host.getColor(R.color.text_primary))
                etQuery.visibility = View.VISIBLE
                renderSearchResults(etQuery.text.toString())
            }
        }

        btnTabSearch.setOnClickListener { setTab(false) }
        btnTabTags.setOnClickListener { setTab(true) }
        etQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!showingTags) renderSearchResults(s?.toString().orEmpty())
            }
        })

        setTab(false)

        dialog = host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("笔记内搜索与标记")
                .setView(root)
                .setNegativeButton("关闭", null)
        )
    }

    /**
     * OneNote 风格快捷标记与日期时间戳面板：点日期/时间直接落页，点标记预设带模板打开文字编辑器。
     */
    fun showQuickStampDialog(pageX: Float? = null, pageY: Float? = null) {
        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(12f), dp(18f), dp(8f))
        }

        var dialog: AlertDialog? = null

        val items = buildList<Pair<String, () -> Unit>> {
            NoteStamps.PRESETS.forEach { stamp ->
                add("${stamp.icon} ${stamp.label}" to {
                    val (defX, defY) = host.defaultInsertPoint()
                    showTextDialog(
                        existing = null,
                        x = pageX ?: defX,
                        y = pageY ?: defY,
                        initialText = stamp.template,
                        initialColor = stamp.defaultColor,
                    )
                })
            }
            add("📅 插入今日日期" to {
                host.insertQuickStamp(NoteStamps.dateStamp(), PenPresets.BLACK.hex, pageX, pageY)
            })
            add("🕒 插入日期时间" to {
                host.insertQuickStamp(NoteStamps.dateTimeStamp(), PenPresets.BLACK.hex, pageX, pageY)
            })
        }

        root.addView(TextView(host).apply {
            text = "插入 ☐ 待办后，点击方框即可直接勾选完成；所有标记均可在「笔记内搜索」中一键汇总。"
            textSize = 12f
            setTextColor(host.getColor(R.color.text_tertiary))
            setPadding(0, 0, 0, dp(10f))
        })

        items.chunked(2).forEach { pair ->
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8f) }
            }
            pair.forEachIndexed { idx, (label, action) ->
                row.addView(Button(host).apply {
                    text = label
                    textSize = 13f
                    isAllCaps = false
                    stateListAnimator = null
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(host.getColor(R.color.text_primary))
                    setBackgroundResource(R.drawable.bg_button_secondary)
                    layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply {
                        if (idx == 0 && pair.size == 2) marginEnd = dp(8f)
                    }
                    setOnClickListener {
                        dialog?.dismiss()
                        action()
                    }
                })
            }
            if (pair.size == 1) {
                row.addView(View(host), LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginStart = dp(8f) })
            }
            root.addView(row)
        }

        dialog = host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("插入标记与时间戳")
                .setView(root)
                .setNegativeButton("取消", null)
        )
    }

    /**
     * 编辑指定页书签标题（长按顶栏书签图标时唤起，支持自定义标题或清除书签）。
     */
    fun showEditBookmarkDialog(pageIndex: Int = host.currentPageIndex()) {
        val page = host.currentNote().pages.getOrNull(pageIndex) ?: return
        val existing = page.bookmark.orEmpty()
        val et = EditText(host).apply {
            hint = "输入章节或书签名称（如：会议结论）"
            setText(existing.ifEmpty { "第 ${pageIndex + 1} 页" })
            setSelection(text.length)
        }
        val wrap = LinearLayout(host).apply {
            setPadding(dp(20f), dp(10f), dp(20f), 0)
            addView(et, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        val builder = AlertDialog.Builder(host)
            .setTitle("第 ${pageIndex + 1} 页书签")
            .setView(wrap)
            .setPositiveButton("保存") { _, _ ->
                host.updatePageBookmark(pageIndex, et.text.toString())
            }
            .setNegativeButton("取消", null)
        if (existing.isNotEmpty()) {
            builder.setNeutralButton("移除书签") { _, _ ->
                host.updatePageBookmark(pageIndex, null)
            }
        }
        val dialog = host.presentModal(builder)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        et.requestFocus()
    }

    /**
     * 离散档位画笔/荧光笔设置面板（若 [presetSlotIndex] 非空，确认时同步更新对应顶栏快捷槽位）。
     */
    fun showPenSettingsDialog(highlighter: Boolean, target: Tool, presetSlotIndex: Int? = null) {
        val view = host.layoutInflater.inflate(R.layout.dialog_pen_settings, null)
        val preview = view.findViewById<StrokePreviewView>(R.id.strokePreview)
        val typeChips = view.findViewById<LinearLayout>(R.id.layoutPenTypeChips)
        val colorChips = view.findViewById<LinearLayout>(R.id.layoutPenColorChips)
        val widthChips = view.findViewById<LinearLayout>(R.id.layoutPenWidthChips)

        val tools = host.currentTools()
        var pen = if (highlighter) PenType.HIGHLIGHTER else tools.penType
        var color = if (highlighter) tools.highlighterColor else tools.penColor
        var width = if (highlighter) tools.highlighterWidth else tools.penWidth

        val palette = if (highlighter) PenPresets.HIGHLIGHTERS else PenPresets.CORE_INKS
        val widthOptions = if (highlighter) PenPresets.HIGHLIGHTER_WIDTHS else PenPresets.DISCRETE_WIDTHS

        if (highlighter) {
            view.findViewById<View>(R.id.tvPenTypeLabel).visibility = View.GONE
            view.findViewById<View>(R.id.scrollPenTypeChips).visibility = View.GONE
        }

        lateinit var refresh: () -> Unit
        refresh = {
            preview.update(pen, color, width, "#FFFFFF")
            typeChips.removeAllViews()
            PenType.WRITING.forEach { t ->
                typeChips.addView(Chips.text(host, t.displayName, t == pen) { pen = t; refresh() })
            }
            widthChips.removeAllViews()
            widthOptions.forEach { opt ->
                val selected = abs(opt.width - width) < 0.35f
                widthChips.addView(Chips.text(host, opt.displayName, selected) {
                    width = opt.width
                    refresh()
                })
            }
            colorChips.removeAllViews()
            palette.forEach { s ->
                val selected = s.hex.equals(color, ignoreCase = true)
                colorChips.addView(Chips.text(host, if (selected) "■ ${s.displayName}" else s.displayName, selected) {
                    color = s.hex
                    refresh()
                })
            }
        }
        refresh()

        val title = when {
            presetSlotIndex != null -> "设置快捷槽位 ${presetSlotIndex + 1}"
            highlighter -> "荧光马克笔设置"
            target == Tool.SHAPE -> "几何形状笔设置"
            else -> "画笔设置"
        }

        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle(title)
                .setView(view)
                .setPositiveButton("确定") { _, _ ->
                    var next = if (highlighter) {
                        tools.copy(tool = Tool.HIGHLIGHTER, highlighterColor = color, highlighterWidth = width)
                    } else {
                        tools.withPenColor(color).copy(tool = target, penType = pen, penWidth = width)
                    }
                    if (presetSlotIndex != null) {
                        next = next.savePreset(presetSlotIndex)
                    }
                    host.updateToolState(next)
                }
                .setNegativeButton("取消", null)
        )
    }

    fun showEraserSettingsDialog() {
        val view = host.layoutInflater.inflate(R.layout.dialog_eraser_settings, null)
        val modeChips = view.findViewById<LinearLayout>(R.id.layoutEraserModeChips)
        val sizeChips = view.findViewById<LinearLayout>(R.id.layoutEraserSizeChips)
        val hint = view.findViewById<TextView>(R.id.tvEraserModeHint)
        val preview = view.findViewById<EraserPreviewView>(R.id.eraserPreview)

        val tools = host.currentTools()
        var mode = tools.eraserMode
        var radius = tools.eraserRadius
        val scale = host.canvasViewportScale()

        lateinit var refresh: () -> Unit
        refresh = {
            hint.text = when (mode) {
                EraserMode.PARTIAL -> "只擦掉橡皮经过的线段，适合精细修改"
                EraserMode.STROKE -> "触碰到的整根笔画直接删除，干净迅速"
            }
            modeChips.removeAllViews()
            EraserMode.entries.forEach { m ->
                modeChips.addView(Chips.text(host, m.displayName, m == mode) { mode = m; refresh() })
            }
            sizeChips.removeAllViews()
            EraserSizes.PRESETS.forEachIndexed { idx, r ->
                val label = EraserSizes.LABELS.getOrElse(idx) { "${idx + 1}档" }
                sizeChips.addView(Chips.text(host, label, abs(r - radius) < 1.5f) {
                    radius = r
                    refresh()
                })
            }
            preview.diameterPx = radius * 2f * scale
        }
        refresh()

        var dialog: AlertDialog? = null
        view.findViewById<View>(R.id.btnClearPage).setOnClickListener {
            dialog?.dismiss()
            host.confirmClearPage()
        }
        dialog = host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("橡皮擦设置")
                .setView(view)
                .setPositiveButton("确定") { _, _ ->
                    val changed = radius != tools.eraserRadius
                    host.updateToolState(tools.copy(tool = Tool.ERASER, eraserMode = mode, eraserRadius = EraserSizes.clamp(radius)))
                    if (changed) host.flashEraserPreview()
                }
                .setNegativeButton("取消", null)
        )
    }

    /**
     * 整合面板：本页离线手写识别（OCR）+ Obsidian 双向同步正文编辑。
     */
    fun showRecognitionAndNotesSheet() {
        val curPage = host.currentPage()
        val note = host.currentNote()

        val root = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(14f), dp(20f), dp(8f))
        }

        val ocrHeader = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ocrHeader.addView(TextView(host).apply {
            text = "本页手写识别文本"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(host.getColor(R.color.text_primary))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val tvOcrContent = TextView(host).apply {
            val existingOcr = curPage.recognizedText?.trim().orEmpty()
            text = existingOcr.ifEmpty { "（本页尚未识别，点击右上角「立即识别」提取文字）" }
            textSize = 13f
            setTextColor(host.getColor(R.color.text_secondary))
            setBackgroundResource(R.drawable.bg_page_thumb)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            setLineSpacing(dp(3f).toFloat(), 1f)
        }

        val btnRunOcr = Chips.text(host, "立即识别", false) {
            tvOcrContent.text = "正在本地识别本页手写内容…"
            host.recognizeCurrentPageInline { resultText ->
                tvOcrContent.text = resultText.ifEmpty { "（未识别出文字）" }
            }
        }
        val btnCopyOcr = Chips.text(host, "复制文本", false) {
            val txt = host.currentPage().recognizedText?.trim().orEmpty()
            if (txt.isEmpty()) {
                host.showStatus("暂无可复制的识别文本")
            } else {
                val cm = host.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AdNote OCR", txt))
                host.showStatus("已复制本页识别文字")
            }
        }
        ocrHeader.addView(btnRunOcr)
        ocrHeader.addView(btnCopyOcr)
        root.addView(ocrHeader)
        root.addView(tvOcrContent, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(6f); bottomMargin = dp(16f) })

        root.addView(TextView(host).apply {
            text = "Obsidian 笔记正文备注（双向保护合并，同步绝不覆盖）"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(host.getColor(R.color.text_primary))
            setPadding(0, 0, 0, dp(6f))
        })

        val etMd = EditText(host).apply {
            setText(note.userMarkdown.orEmpty())
            hint = "在电脑 Obsidian 编写的正文与 [[双链]] 会同步至此，也可在此补充备注…"
            textSize = 14f
            setTextColor(host.getColor(R.color.text_primary))
            setBackgroundResource(R.drawable.bg_page_thumb)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            gravity = Gravity.TOP
            minLines = 5
        }
        root.addView(etMd, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        val scroll = ScrollView(host).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(root)
        }

        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("手写识别与 Obsidian 备注")
                .setView(scroll)
                .setPositiveButton("保存备注") { _, _ ->
                    host.saveUserMarkdown(etMd.text.toString())
                }
                .setNegativeButton("关闭", null)
        )
    }

    fun showPageTemplateDialog() {
        val note = host.currentNote()
        if (note.isPdf) return
        val dialogView = host.layoutInflater.inflate(R.layout.dialog_paper_template, null)
        val cbApplyToAllPages = dialogView.findViewById<CheckBox>(R.id.cbApplyToAllPages)
        val currentPage = host.currentPage()
        val picker = TemplatePicker(
            context = host,
            categoryContainer = dialogView.findViewById(R.id.layoutTemplateCategoryChips),
            templateContainer = dialogView.findViewById(R.id.layoutTemplateChips),
            colorContainer = dialogView.findViewById(R.id.layoutColorChips),
            initialTemplate = currentPage.template,
            initialColor = currentPage.backgroundColor,
        )
        dialogView.findViewById<TextView>(R.id.tvBackgroundState).text =
            if (currentPage.backgroundImage != null) "已有自定义底图" else ""

        var dialog: AlertDialog? = null
        dialogView.findViewById<View>(R.id.btnCustomBackground).setOnClickListener {
            dialog?.dismiss()
            host.launchPickBackground(cbApplyToAllPages.isChecked)
        }
        dialogView.findViewById<View>(R.id.btnClearBackground).setOnClickListener {
            dialog?.dismiss()
            host.applyPageSettings(cbApplyToAllPages.isChecked) { it.copy(backgroundImage = null) }
        }

        dialog = host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("底纹与纸张")
                .setView(dialogView)
                .setPositiveButton("应用") { _, _ ->
                    host.applyPageSettings(cbApplyToAllPages.isChecked) {
                        it.copy(template = picker.selectedTemplate, backgroundColor = picker.selectedColor)
                    }
                }
                .setNegativeButton("取消", null)
        )
    }

    fun showPageOverview(startWithOutline: Boolean = false) {
        val view = host.layoutInflater.inflate(R.layout.dialog_page_overview, null)
        val rv = view.findViewById<RecyclerView>(R.id.rvPages)
        val tvHint = view.findViewById<TextView>(R.id.tvOverviewHint)
        val btnThumbs = view.findViewById<Button>(R.id.btnOverviewThumbs)
        val btnOutline = view.findViewById<Button>(R.id.btnOverviewOutline)

        val canEdit = PageOps.canEditStructure(host.currentNote())
        val span = if (host.resources.configuration.screenWidthDp >= 600) 4 else 3
        val thumbW = (host.resources.displayMetrics.widthPixels * 0.72f / span).toInt()
        var dialog: AlertDialog? = null

        lateinit var thumbAdapter: PageOverviewAdapter
        lateinit var outlineAdapter: PageOutlineAdapter

        thumbAdapter = PageOverviewAdapter(
            scope = host.lifecycleScope,
            pdfRenderer = host.currentPdfRenderer(),
            assets = host.currentAssets(),
            thumbWidthPx = thumbW,
            onClick = { index ->
                dialog?.dismiss()
                host.goToPage(index)
            },
            onLongClick = { index, _ ->
                if (canEdit) showSinglePageActionsDialog(index) {
                    thumbAdapter.submit(host.currentNote().pages, host.currentPageIndex())
                }
            },
        )

        outlineAdapter = PageOutlineAdapter(
            onPageClick = { index ->
                dialog?.dismiss()
                host.goToPage(index)
            },
            onEditBookmarkClick = { index ->
                val curBookmark = host.currentNote().pages[index].bookmark
                promptText("第 ${index + 1} 页书签", curBookmark ?: "第 ${index + 1} 页") { title ->
                    val clean = title.trim().ifEmpty { null }
                    val targetId = host.currentNote().pages[index].id
                    host.applyPageSettings(allPages = false, targetPageId = targetId) { p -> p.copy(bookmark = clean) }
                    outlineAdapter.submit(host.currentNote().pages, host.currentPageIndex())
                    thumbAdapter.submit(host.currentNote().pages, host.currentPageIndex())
                }
            },
        )

        fun setOverviewMode(isOutline: Boolean) {
            if (isOutline) {
                btnOutline.setBackgroundResource(R.drawable.bg_chip_selected)
                btnOutline.setTextColor(host.getColor(R.color.white))
                btnThumbs.setBackgroundResource(android.R.color.transparent)
                btnThumbs.setTextColor(host.getColor(R.color.text_primary))
                tvHint.text = "点按跳转页面；右侧按钮可添加或修改章节书签"
                rv.layoutManager = LinearLayoutManager(host)
                rv.adapter = outlineAdapter
                outlineAdapter.submit(host.currentNote().pages, host.currentPageIndex())
            } else {
                btnThumbs.setBackgroundResource(R.drawable.bg_chip_selected)
                btnThumbs.setTextColor(host.getColor(R.color.white))
                btnOutline.setBackgroundResource(android.R.color.transparent)
                btnOutline.setTextColor(host.getColor(R.color.text_primary))
                tvHint.text = if (canEdit) "点按跳转；长按缩略图可移动、复制或删除该页" else "点按页面即可跳转"
                rv.layoutManager = GridLayoutManager(host, span)
                rv.adapter = thumbAdapter
                thumbAdapter.submit(host.currentNote().pages, host.currentPageIndex())
            }
            rv.scrollToPosition(host.currentPageIndex())
        }

        btnThumbs.setOnClickListener { setOverviewMode(false) }
        btnOutline.setOnClickListener { setOverviewMode(true) }
        setOverviewMode(startWithOutline)

        val builder = AlertDialog.Builder(host)
            .setTitle("页面缩略图与目录（共 ${host.currentNote().pages.size} 页）")
            .setView(view)
            .setNegativeButton("关闭", null)
        if (canEdit) {
            builder.setNeutralButton("末尾加页") { _, _ -> host.insertPageAtEnd() }
        }
        dialog = host.presentModal(builder)
    }

    fun showSinglePageActionsDialog(index: Int, onChanged: () -> Unit) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += "编辑此页书签" to { showEditBookmarkDialog(index); onChanged() }
        actions += "在此页后插入空白页" to { host.insertPageAfter(index); onChanged() }
        actions += "复制此页" to { host.duplicatePage(index); onChanged() }
        if (index > 0) actions += "向前移动一页" to { host.movePage(index, index - 1); onChanged() }
        if (index < host.currentNote().pages.lastIndex) actions += "向后移动一页" to { host.movePage(index, index + 1); onChanged() }
        if (host.currentNote().pages.size > 1) {
            actions += "删除此页" to { host.confirmDeletePage(index, onChanged) }
        }
        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("第 ${index + 1} 页操作")
                .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
                .setNegativeButton("取消", null)
        )
    }

    fun showDockPositionDialog() {
        val options = DockPosition.entries.map { it.displayName }.toTypedArray()
        val currentIdx = DockPosition.entries.indexOf(host.currentTools().dockPosition)
        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("工具栏停靠位置")
                .setSingleChoiceItems(options, currentIdx) { dialog, which ->
                    val chosen = DockPosition.entries[which]
                    dialog.dismiss()
                    host.changeDockPosition(chosen)
                }
                .setNegativeButton("取消", null)
        )
    }

    fun showLayersDialog() {
        val container = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(8f), dp(16f), 0)
        }
        val scroll = ScrollView(host).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(container)
        }

        lateinit var rebuild: () -> Unit
        fun changeLayers(newLayers: List<Layer>, contentFilter: ((Int) -> Boolean)? = null) {
            val before = host.currentPage()
            var after = before.copy(layers = newLayers)
            if (contentFilter != null) {
                after = after.copy(
                    strokes = after.strokes.filter { contentFilter(it.layer) },
                    texts = after.texts.filter { contentFilter(it.layer) },
                    images = after.images.filter { contentFilter(it.layer) },
                )
            }
            host.commitPageEdit(before, after)
            rebuild()
        }

        rebuild = {
            container.removeAllViews()
            val layers = host.currentPage().layers
            val active = host.activeLayerId()
            layers.asReversed().forEach { layer ->
                val row = LinearLayout(host).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6f), 0, dp(6f))
                }
                row.addView(Chips.text(host, (if (layer.id == active) "● " else "○ ") + layer.name, layer.id == active) {
                    host.setActiveLayerId(layer.id)
                    rebuild()
                })
                row.addView(Chips.text(host, if (layer.visible) "可见" else "已隐藏", false) {
                    changeLayers(host.currentPage().layers.map { if (it.id == layer.id) it.copy(visible = !it.visible) else it })
                })
                val idx = layers.indexOf(layer)
                if (idx < layers.lastIndex) row.addView(Chips.text(host, "上移", false) {
                    changeLayers(layers.toMutableList().apply { add(idx + 1, removeAt(idx)) })
                })
                if (idx > 0) row.addView(Chips.text(host, "下移", false) {
                    changeLayers(layers.toMutableList().apply { add(idx - 1, removeAt(idx)) })
                })
                container.addView(row)
            }
            val actions = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(Chips.text(host, "＋ 新建图层", false) {
                val ls = host.currentPage().layers
                val id = (ls.maxOfOrNull { it.id } ?: 0) + 1
                changeLayers(ls + Layer(id, "图层 ${ls.size + 1}"))
                host.setActiveLayerId(id)
                rebuild()
            })
            actions.addView(Chips.text(host, "重命名", false) {
                val target = host.currentPage().layers.first { it.id == host.activeLayerId() }
                promptText("重命名图层", target.name) { name ->
                    changeLayers(host.currentPage().layers.map { if (it.id == target.id) it.copy(name = name) else it })
                }
            })
            if (layers.size > 1) actions.addView(Chips.text(host, "删除当前层", false) {
                val target = host.activeLayerId()
                host.presentModal(
                    AlertDialog.Builder(host)
                        .setTitle("删除当前图层？")
                        .setMessage("该图层上的笔迹、文字和图片会一并移除（可撤销）。")
                        .setPositiveButton("删除") { _, _ ->
                            changeLayers(host.currentPage().layers.filterNot { it.id == target }) { it != target }
                            host.clearActiveLayerOverride()
                            rebuild()
                        }
                        .setNegativeButton("取消", null)
                )
            })
            container.addView(actions)
        }
        rebuild()

        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("图层管理")
                .setView(scroll)
                .setPositiveButton("完成", null)
        )
    }

    fun showTextDialog(
        existing: TextBox?,
        x: Float,
        y: Float,
        initialText: String = "",
        initialColor: String? = null,
    ) {
        val view = host.layoutInflater.inflate(R.layout.dialog_text_edit, null)
        val et = view.findViewById<EditText>(R.id.etText)
        val sizeChips = view.findViewById<LinearLayout>(R.id.layoutTextSizeChips)
        val colorChips = view.findViewById<LinearLayout>(R.id.layoutTextColorChips)
        val tvLink = view.findViewById<TextView>(R.id.tvTextLink)
        val tools = host.currentTools()
        var size = existing?.size ?: tools.textSize
        var color = existing?.color ?: initialColor ?: tools.textColor
        var link = existing?.linkPageId
        et.setText(existing?.text ?: initialText)
        et.setSelection(et.text.length)

        lateinit var refresh: () -> Unit
        refresh = {
            sizeChips.removeAllViews()
            TEXT_SIZES.forEach { s ->
                sizeChips.addView(Chips.text(host, s.toInt().toString(), s == size) { size = s; refresh() })
            }
            colorChips.removeAllViews()
            PenPresets.CORE_INKS.forEach { st ->
                colorChips.addView(Chips.text(host, st.displayName, st.hex.equals(color, true)) { color = st.hex; refresh() })
            }
            val idx = host.currentNote().pages.indexOfFirst { it.id == link }
            tvLink.text = if (idx >= 0) "点击跳转第 ${idx + 1} 页" else "无跳转链接"
        }
        refresh()
        view.findViewById<View>(R.id.btnTextLink).setOnClickListener {
            val labels = listOf("不链接") + host.currentNote().pages.mapIndexed { i, p ->
                "第 ${i + 1} 页" + (p.bookmark?.let { " · $it" } ?: "")
            }
            host.presentModal(
                AlertDialog.Builder(host)
                    .setTitle("链接到页面")
                    .setItems(labels.toTypedArray()) { _, which ->
                        link = if (which == 0) null else host.currentNote().pages[which - 1].id
                        refresh()
                    }
            )
        }

        val builder = AlertDialog.Builder(host)
            .setTitle(if (existing == null) "添加文字框" else "编辑文字框")
            .setView(view)
            .setPositiveButton("确定") { _, _ ->
                val text = et.text.toString().trimEnd()
                val before = host.currentPage()
                host.updateToolState(tools.copy(textSize = size, textColor = color))
                val after = when {
                    existing == null && text.isBlank() -> before
                    existing == null -> before.copy(
                        texts = before.texts + TextBox(
                            x = x, y = y, text = text, size = size, color = color,
                            layer = host.activeLayerId(), linkPageId = link,
                        ),
                    )
                    text.isBlank() -> before.copy(texts = before.texts.filterNot { it.id == existing.id })
                    else -> before.copy(texts = before.texts.map {
                        if (it.id == existing.id) it.copy(text = text, size = size, color = color, linkPageId = link) else it
                    })
                }
                host.commitPageEdit(before, after)
            }
            .setNegativeButton("取消", null)
        if (existing != null) {
            builder.setNeutralButton("删除") { _, _ ->
                val before = host.currentPage()
                host.commitPageEdit(before, before.copy(texts = before.texts.filterNot { it.id == existing.id }))
            }
        }
        val dialog = host.presentModal(builder)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        et.requestFocus()
    }

    /**
     * 安静无闪屏的录音列表回放面板（废除旧版每 500ms 整屏闪烁的声墨半透明动画）。
     */
    fun showRecordingsDialog() {
        val note = host.currentNote()
        if (note.recordings.isEmpty()) {
            host.showStatus("暂无录音，可在工具箱中点击「开始后台录音」")
            return
        }
        val container = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(8f), dp(16f), 0)
        }
        val player = host.audioPlayer()
        var dialog: AlertDialog? = null
        lateinit var rebuild: () -> Unit
        rebuild = {
            container.removeAllViews()
            host.currentNote().recordings.forEachIndexed { i, rec ->
                val pageIdx = host.currentNote().pages.indexOfFirst { it.id == rec.pageId }
                val row = LinearLayout(host).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4f), 0, dp(4f))
                }
                row.addView(TextView(host).apply {
                    text = "录音 ${i + 1} · ${host.formatDuration(rec.durationMs)}" +
                        if (pageIdx >= 0) " · 第 ${pageIdx + 1} 页" else ""
                    textSize = 13f
                    setTextColor(host.getColor(R.color.text_primary))
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val playing = player.playingPath == rec.id
                row.addView(Chips.text(host, if (playing) "停止" else "播放", playing) {
                    if (playing) {
                        player.stop()
                    } else runCatching {
                        if (pageIdx >= 0 && pageIdx != host.currentPageIndex()) host.goToPage(pageIdx)
                        player.play(AdNoteApp.instance.repository.assetFile(note.id, rec.path), rec.id) {
                            host.runOnUiThread { rebuild() }
                        }
                    }.onFailure { host.showStatus("无法播放：${it.message}") }
                    rebuild()
                })
                if (pageIdx >= 0) row.addView(Chips.text(host, "跳转页", false) {
                    dialog?.dismiss()
                    host.goToPage(pageIdx)
                })
                row.addView(Chips.text(host, "删除", false) {
                    player.stop()
                    host.deleteRecording(rec.id, rec.path)
                    rebuild()
                })
                container.addView(row)
            }
        }
        rebuild()
        dialog = host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("录音记录")
                .setView(ScrollView(host).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    addView(container)
                })
                .setPositiveButton("关闭") { _, _ -> player.stop() }
        )
    }

    fun showEditMetadataDialog() {
        val note = host.currentNote()
        val dialogView = host.layoutInflater.inflate(R.layout.dialog_edit_note, null)
        val etTitle = dialogView.findViewById<EditText>(R.id.etDialogTitle)
        val etFolder = dialogView.findViewById<EditText>(R.id.etDialogFolder)
        val etTags = dialogView.findViewById<EditText>(R.id.etDialogTags)

        etTitle.setText(note.title)
        etFolder.setText(note.folder)
        etTags.setText(note.tags.joinToString(", "))

        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("笔记标题与分类")
                .setView(dialogView)
                .setPositiveButton("保存") { _, _ ->
                    val newTitle = etTitle.text.toString().trim().ifEmpty { note.title }
                    val newFolder = etFolder.text.toString().trim().trim('/').ifEmpty { Note.DEFAULT_FOLDER }
                    val newTags = etTags.text.toString().split(',', '，')
                        .map { it.trim().removePrefix("#") }
                        .filter { it.isNotEmpty() }
                    host.saveMetadata(newTitle, newFolder, newTags)
                }
                .setNegativeButton("取消", null)
        )
    }

    fun showRecolorSelectionDialog() {
        val palette = PenPresets.CORE_INKS
        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("修改选区墨色")
                .setItems(palette.map { it.displayName }.toTypedArray()) { _, which ->
                    host.recolorSelectionTo(palette[which].hex)
                }
                .setNegativeButton("取消", null)
        )
    }

    fun showMoveSelectionToLayerDialog() {
        val layers = host.currentPage().layers
        if (layers.size < 2) {
            host.showStatus("当前仅有 1 个图层，可在工具箱「图层管理」中新建")
            return
        }
        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle("移动到图层")
                .setItems(layers.map { it.name }.toTypedArray()) { _, which ->
                    host.moveSelectionToLayerId(layers[which].id)
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun askPin(title: String, onPin: (String) -> Unit) {
        val et = EditText(host).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "4–12 位数字"
        }
        val wrap = LinearLayout(host).apply {
            setPadding(dp(20f), dp(10f), dp(20f), 0)
            addView(et, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        val dialog = host.presentModal(
            AlertDialog.Builder(host)
                .setTitle(title)
                .setView(wrap)
                .setPositiveButton("确定") { _, _ -> onPin(et.text.toString()) }
                .setNegativeButton("取消", null)
        )
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        et.requestFocus()
    }

    private fun promptText(title: String, initial: String, onOk: (String) -> Unit) {
        val et = EditText(host).apply {
            setText(initial)
            setSelection(initial.length)
        }
        val wrap = LinearLayout(host).apply {
            setPadding(dp(20f), dp(10f), dp(20f), 0)
            addView(et, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        host.presentModal(
            AlertDialog.Builder(host)
                .setTitle(title)
                .setView(wrap)
                .setPositiveButton("确定") { _, _ -> et.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onOk) }
                .setNegativeButton("取消", null)
        )
    }

    companion object {
        private val TEXT_SIZES = listOf(24f, 32f, 40f, 56f, 72f)
    }
}
