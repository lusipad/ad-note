package com.adnote

import com.adnote.ink.VerticalSpaceOp
import com.adnote.model.ImageItem
import com.adnote.model.InNoteSearch
import com.adnote.model.InkPoint
import com.adnote.model.Note
import com.adnote.model.NoteStamps
import com.adnote.model.Page
import com.adnote.model.PenPresets
import com.adnote.model.PenType
import com.adnote.model.Stroke
import com.adnote.model.TapeMask
import com.adnote.model.TextBox
import com.adnote.model.Tool
import com.adnote.model.ToolState
import com.adnote.ui.TimeFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class SotaOneNoteFeaturesTest {

    // -------------------------------------------------------------------------
    // 1. Tool.SPACE & ToolState JSON compatibility
    // -------------------------------------------------------------------------

    @Test
    fun toolSpaceSerializesAndPreservesDefaultPresetsAndLegacyMigration() {
        val state = ToolState(tool = Tool.SPACE)
        val json = ToolState.toJson(state)
        assertTrue(json.contains("\"SPACE\""))

        val restored = ToolState.fromJson(json)
        assertEquals(Tool.SPACE, restored.tool)
        assertNull(restored.activePresetIndex())

        // 默认 3 槽预设完整保留
        assertEquals(3, restored.presets.size)
        assertEquals(PenType.FOUNTAIN, restored.presets[0].penType)
        assertEquals(PenPresets.BLACK.hex, restored.presets[0].color)
        assertEquals(PenPresets.WIDTH_FINE, restored.presets[0].width, 0.001f)

        assertEquals(PenType.BALLPOINT, restored.presets[1].penType)
        assertEquals(PenPresets.RED.hex, restored.presets[1].color)
        assertEquals(PenPresets.WIDTH_MEDIUM, restored.presets[1].width, 0.001f)

        assertEquals(Tool.HIGHLIGHTER, restored.presets[2].tool)
        assertEquals(PenPresets.HIGHLIGHTERS.first().hex, restored.presets[2].color)
        assertEquals(PenPresets.HIGHLIGHTER_WIDTH, restored.presets[2].width, 0.001f)

        // 旧版 LASER / TAPE 兼容迁移不受影响
        assertEquals(Tool.PEN, ToolState.fromJson("""{"tool":"LASER"}""").tool)
        assertEquals(Tool.PEN, ToolState.fromJson("""{"tool":"TAPE"}""").tool)
    }

    // -------------------------------------------------------------------------
    // 2. VerticalSpaceOp
    // -------------------------------------------------------------------------

    @Test
    fun verticalSpaceInsertShiftsAllItemTypesBelowSplitAndExtendsPageHeight() {
        val upperStroke = Stroke(
            id = "s-up",
            points = listOf(InkPoint(50f, 100f), InkPoint(200f, 140f)),
            width = 4f,
        )
        // 跨越 splitY=300 但垂直中点 (260+310)/2 = 285 < 300 -> 保持在上方不撕裂
        val crossingMostlyAbove = Stroke(
            id = "s-cross-up",
            points = listOf(InkPoint(50f, 260f), InkPoint(100f, 310f)),
            width = 4f,
        )
        // 跨越 splitY=300 且垂直中点 (290+360)/2 = 325 >= 300 -> 随下方内容下移
        val crossingMostlyBelow = Stroke(
            id = "s-cross-down",
            points = listOf(InkPoint(50f, 290f), InkPoint(100f, 360f)),
            width = 4f,
        )
        val lowerStroke = Stroke(
            id = "s-down",
            points = listOf(InkPoint(50f, 400f), InkPoint(200f, 920f)),
            width = 4f,
        )
        val upperText = TextBox(id = "t-up", x = 40f, y = 180f, text = "标题")
        val lowerText = TextBox(id = "t-down", x = 40f, y = 320f, text = "正文")
        val lowerImage = ImageItem(id = "img-down", path = "images/a.png", x = 40f, y = 450f, width = 200f, height = 100f)
        val lowerTape = TapeMask(id = "tape-down", x = 40f, y = 350f, width = 120f, height = 36f)

        val page = Page(
            id = "p1",
            width = 1000,
            height = 1000,
            strokes = listOf(upperStroke, crossingMostlyAbove, crossingMostlyBelow, lowerStroke),
            texts = listOf(upperText, lowerText),
            images = listOf(lowerImage),
            tapes = listOf(lowerTape),
        )

        val res = VerticalSpaceOp.shift(page, splitY = 300f, deltaY = 150f)
        assertEquals(150f, res.appliedDeltaY, 0.01f)
        assertEquals(5, res.movedCount) // crossingMostlyBelow, lowerStroke, lowerText, lowerImage, lowerTape

        // 上方元素不动
        assertEquals(100f, res.page.strokes[0].points[0].y, 0.01f)
        assertEquals(260f, res.page.strokes[1].points[0].y, 0.01f)
        assertEquals(180f, res.page.texts[0].y, 0.01f)

        // 下方元素全部精确下移 150px
        assertEquals(440f, res.page.strokes[2].points[0].y, 0.01f)
        assertEquals(510f, res.page.strokes[2].points[1].y, 0.01f)
        assertEquals(550f, res.page.strokes[3].points[0].y, 0.01f)
        assertEquals(1070f, res.page.strokes[3].points[1].y, 0.01f)
        assertEquals(470f, res.page.texts[1].y, 0.01f)
        assertEquals(600f, res.page.images[0].y, 0.01f)
        assertEquals(500f, res.page.tapes[0].y, 0.01f)

        // 下移后 maxBottomY = 1072，超过 1000 - 80，应自动延展至 ceil(1072 + 120) = 1192
        assertTrue("页面高度应自动延展，实际为 ${res.page.height}", res.page.height >= 1192)
    }

    @Test
    fun verticalSpaceRemoveClampsToPreventCrushingUpperContent() {
        val upperStroke = Stroke(
            id = "s-up",
            points = listOf(InkPoint(50f, 100f), InkPoint(200f, 200f)),
            width = 4f, // bottom = 202f
        )
        val lowerText = TextBox(id = "t-down", x = 50f, y = 300f, text = "下一段")
        val page = Page(
            id = "p2",
            width = 1000,
            height = 1200,
            strokes = listOf(upperStroke),
            texts = listOf(lowerText),
        )

        // 尝试向上收缩 500px，应被钳制为最多上移到 upperBottom(202) + 16 = 218 => delta = -82
        val res = VerticalSpaceOp.shift(page, splitY = 250f, deltaY = -500f, minPageHeight = 1200)
        assertEquals(1, res.movedCount)
        assertEquals(-82f, res.appliedDeltaY, 0.01f)
        assertEquals(218f, res.page.texts[0].y, 0.01f)
        assertEquals(1200, res.page.height) // 不得收缩低于 minPageHeight

        // 再次尝试向上收缩：间隙已达下限，应返回无变化
        val second = VerticalSpaceOp.shift(res.page, splitY = 210f, deltaY = -50f)
        assertEquals(0, second.movedCount)
        assertEquals(0f, second.appliedDeltaY, 0.001f)
        assertEquals(218f, second.page.texts[0].y, 0.01f)
    }

    @Test
    fun verticalSpaceNoOpWhenEmptyBelowOrTinyDelta() {
        val page = Page(
            id = "p3",
            width = 800,
            height = 1000,
            texts = listOf(TextBox(id = "t1", x = 40f, y = 100f, text = "仅在上方")),
        )
        val noneBelow = VerticalSpaceOp.shift(page, splitY = 500f, deltaY = 120f)
        assertEquals(0, noneBelow.movedCount)
        assertEquals(0f, noneBelow.appliedDeltaY, 0.001f)

        val tiny = VerticalSpaceOp.shift(page, splitY = 50f, deltaY = 0.5f)
        assertEquals(0, tiny.movedCount)
        assertEquals(0f, tiny.appliedDeltaY, 0.001f)
    }

    // -------------------------------------------------------------------------
    // 3. InNoteSearch & Find Tags
    // -------------------------------------------------------------------------

    @Test
    fun inNoteSearchMatchesAcrossSourcesCaseInsensitivelyWithSnippets() {
        val longOcr = "这是一段非常长的手写识别正文内容，用于验证搜索摘要窗口是否能够在关键词 Architecture 周围自动截取并添加省略号提示，确保单行展示清爽不撑爆屏幕。"
        val note = Note(
            title = "架构讨论",
            pages = listOf(
                Page(
                    id = "p1",
                    width = 1000,
                    height = 1400,
                    bookmark = "核心 Architecture 概览",
                    texts = listOf(TextBox(id = "tb1", x = 10f, y = 20f, text = "回顾 architecture 决策")),
                ),
                Page(
                    id = "p2",
                    width = 1000,
                    height = 1400,
                    recognizedText = longOcr,
                ),
            ),
            createdAt = 1L,
            updatedAt = 2L,
            userMarkdown = "Obsidian 补充：architecture review done",
        )

        assertTrue(InNoteSearch.search(note, "   ").isEmpty())

        val matches = InNoteSearch.search(note, "ARCHITECTURE")
        assertEquals(4, matches.size)

        assertEquals(0, matches[0].pageIndex)
        assertEquals("p1", matches[0].pageId)
        assertEquals(InNoteSearch.MatchSource.BOOKMARK, matches[0].source)
        assertEquals("书签", matches[0].source.label)

        assertEquals(0, matches[1].pageIndex)
        assertEquals(InNoteSearch.MatchSource.TEXT_BOX, matches[1].source)

        assertEquals(1, matches[2].pageIndex)
        assertEquals("p2", matches[2].pageId)
        assertEquals(InNoteSearch.MatchSource.OCR, matches[2].source)
        assertTrue(matches[2].snippet.contains("Architecture"))
        assertTrue(matches[2].snippet.startsWith("…") || matches[2].snippet.endsWith("…"))

        assertEquals(-1, matches[3].pageIndex)
        assertNull(matches[3].pageId)
        assertEquals(InNoteSearch.MatchSource.MARKDOWN, matches[3].source)
    }

    @Test
    fun inNoteFindTagsExtractsAllSixTagTypesAndIgnoresMarkdownEmbeds() {
        val note = Note(
            title = "项目周报",
            pages = listOf(
                Page(
                    id = "p1",
                    width = 1000,
                    height = 1400,
                    texts = listOf(
                        TextBox(id = "tb-todo", x = 10f, y = 20f, text = "☐ 提交测试报告\n☑ 完成接口评审"),
                        TextBox(id = "tb-star", x = 10f, y = 120f, text = "★ Q4 核心指标"),
                    ),
                    recognizedText = "? 是否需要兼容旧版\n! 内存上限 256MB\n普通正文行",
                ),
            ),
            createdAt = 1L,
            updatedAt = 2L,
            userMarkdown = "![[page-001.svg]]\n![diagram](img.png)\n◆ 尝试增量同步方案",
        )

        val tags = InNoteSearch.findTags(note)
        assertEquals(6, tags.size)

        assertEquals("☐", tags[0].tagIcon)
        assertEquals("待办", tags[0].tagLabel)
        assertEquals("提交测试报告", tags[0].text)
        assertEquals("tb-todo", tags[0].textBoxId)
        assertEquals(0, tags[0].pageIndex)

        assertEquals("☑", tags[1].tagIcon)
        assertEquals("已完成", tags[1].tagLabel)
        assertEquals("完成接口评审", tags[1].text)

        assertEquals("★", tags[2].tagIcon)
        assertEquals("重点", tags[2].tagLabel)
        assertEquals("tb-star", tags[2].textBoxId)

        assertEquals("?", tags[3].tagIcon)
        assertEquals("疑问", tags[3].tagLabel)
        assertNull(tags[3].textBoxId)

        assertEquals("!", tags[4].tagIcon)
        assertEquals("关键", tags[4].tagLabel)

        assertEquals("◆", tags[5].tagIcon)
        assertEquals("灵感", tags[5].tagLabel)
        assertEquals(-1, tags[5].pageIndex)
        assertFalse(tags.any { it.text.contains("page-001.svg") })
    }

    // -------------------------------------------------------------------------
    // 4. NoteStamps
    // -------------------------------------------------------------------------

    @Test
    fun noteStampsPresetsDateFormattingAndChecklistToggle() {
        assertEquals(5, NoteStamps.PRESETS.size)
        assertEquals(listOf("todo", "important", "question", "key", "idea"), NoteStamps.PRESETS.map { it.id })
        assertEquals("☐ ", NoteStamps.PRESETS.first().template)

        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 14, 9, 5, 0)
            set(Calendar.MILLISECOND, 0)
        }
        assertEquals("2026-12-14", NoteStamps.dateStamp(cal.timeInMillis))
        assertEquals("2026-12-14 09:05", NoteStamps.dateTimeStamp(cal.timeInMillis))

        assertEquals("☑ 写周报", NoteStamps.toggleChecklistPrefix("☐ 写周报"))
        assertEquals("☐ 写周报", NoteStamps.toggleChecklistPrefix("☑ 写周报"))
        assertEquals("  ☑ 缩进项\n第二行", NoteStamps.toggleChecklistPrefix("  ☐ 缩进项\n第二行"))
        assertNull(NoteStamps.toggleChecklistPrefix("普通文字"))
        assertNull(NoteStamps.toggleChecklistPrefix("   "))
    }

    // -------------------------------------------------------------------------
    // 5. TimeFormatter
    // -------------------------------------------------------------------------

    @Test
    fun timeFormatterFormatsAllRelativeRangesCleanly() {
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.MARCH, 15, 14, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        // 刚刚（含轻微未来时钟偏移）
        assertEquals("刚刚", TimeFormatter.formatRelative(now, now))
        assertEquals("刚刚", TimeFormatter.formatRelative(now - 45_000L, now))
        assertEquals("刚刚", TimeFormatter.formatRelative(now + 30_000L, now))

        // 分钟前
        assertEquals("1 分钟前", TimeFormatter.formatRelative(now - 60_000L, now))
        assertEquals("42 分钟前", TimeFormatter.formatRelative(now - 42 * 60_000L, now))

        // 今天
        val earlierToday = Calendar.getInstance().apply {
            set(2026, Calendar.MARCH, 15, 9, 5, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals("今天 09:05", TimeFormatter.formatRelative(earlierToday, now))

        // 昨天
        val yesterday = Calendar.getInstance().apply {
            set(2026, Calendar.MARCH, 14, 21, 15, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals("昨天 21:15", TimeFormatter.formatRelative(yesterday, now))

        // 同年更早
        val sameYear = Calendar.getInstance().apply {
            set(2026, Calendar.JANUARY, 8, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals("01-08", TimeFormatter.formatRelative(sameYear, now))

        // 跨年
        val lastYear = Calendar.getInstance().apply {
            set(2025, Calendar.NOVEMBER, 20, 18, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals("2025-11-20", TimeFormatter.formatRelative(lastYear, now))

        // 跨年边界昨天（1 月 1 日看 12 月 31 日）
        val jan1 = Calendar.getInstance().apply {
            set(2026, Calendar.JANUARY, 1, 8, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dec31 = Calendar.getInstance().apply {
            set(2025, Calendar.DECEMBER, 31, 22, 40, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals("昨天 22:40", TimeFormatter.formatRelative(dec31, jan1))
    }
}
