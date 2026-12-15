package com.adnote

import com.adnote.ink.InkFilter
import com.adnote.ink.Ruler
import com.adnote.ink.ShapeRecognizer
import com.adnote.ink.StrokeGeometry
import com.adnote.model.InkPoint
import com.adnote.model.Note
import com.adnote.model.Page
import com.adnote.model.PenType
import com.adnote.model.Stroke
import com.adnote.model.Tool
import com.adnote.model.ToolState
import com.adnote.storage.NoteRepository
import com.adnote.storage.NoteSortOrder
import com.adnote.storage.NoteSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SotaFeaturesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun starredNotesAndMultiSortOrderWorkCorrectly() {
        val n1 = NoteSummary(
            id = "1", title = "B 周会纪要", folder = "工作",
            updatedAt = 1000L, createdAt = 500L, pageCount = 2, isStarred = false,
            snippet = "讨论 Q4 路线图",
        )
        val n2 = NoteSummary(
            id = "2", title = "A 架构设计", folder = "工作",
            updatedAt = 800L, createdAt = 900L, pageCount = 10, isStarred = true,
            snippet = "核心模块拆分",
        )
        val n3 = NoteSummary(
            id = "3", title = "C 读书笔记", folder = "读书",
            updatedAt = 2000L, createdAt = 100L, pageCount = 5, isStarred = false,
            snippet = "第三章摘录",
        )
        val all = listOf(n1, n2, n3)

        val starredOnly = NoteSummary.filter(all, "", onlyStarred = true)
        assertEquals(listOf("2"), starredOnly.map { it.id })

        val byUpdated = NoteSummary.filter(all, "", sortOrder = NoteSortOrder.UPDATED_DESC)
        assertEquals(listOf("2", "3", "1"), byUpdated.map { it.id })

        val byPages = NoteSummary.filter(all, "", sortOrder = NoteSortOrder.PAGES_DESC)
        assertEquals(listOf("2", "3", "1"), byPages.map { it.id })
    }

    @Test
    fun repositoryBatchOperationsAndStarToggle() {
        val repo = NoteRepository(tempFolder.root)
        val a = repo.create("笔记 A", "收件箱", 1404, 1872, now = 100L)
        val b = repo.create("笔记 B", "收件箱", 1404, 1872, now = 200L)

        val toggled = repo.toggleStar(a.id)!!
        assertTrue(toggled.isStarred)
        assertFalse(repo.toggleStar(a.id)!!.isStarred)

        assertEquals(2, repo.batchMoveToFolder(listOf(a.id, b.id), "项目/核心", now = 500L))
        assertEquals("项目/核心", repo.load(a.id)!!.folder)
        assertEquals("项目/核心", repo.load(b.id)!!.folder)

        assertEquals(2, repo.batchAddTags(listOf(a.id, b.id), listOf("#重点", "里程碑"), now = 600L))
        assertEquals(listOf("重点", "里程碑"), repo.load(a.id)!!.tags)
    }

    @Test
    fun recognizesSingleStrokeArrow() {
        val shaft = (0..20).map { i -> InkPoint(i * 10f, 100f, 0.6f) }
        val wing = (1..6).map { i -> InkPoint(200f - i * 5f, 100f - i * 3.5f, 0.6f) }
        val result = ShapeRecognizer.recognize(shaft + wing)
        assertNotNull(result)
        assertEquals(ShapeRecognizer.Kind.ARROW, result!!.kind)
    }

    @Test
    fun rulerMagneticAngleSnappingAndReadout() {
        val r0 = Ruler(cx = 500f, cy = 500f, angle = Math.toRadians(44.0).toFloat())
        val snapped = r0.withMagneticSnap(snapToleranceDeg = 2.5f)
        assertEquals(45.0f, snapped.angleDegrees, 0.05f)

        val unsnapped = Ruler(cx = 500f, cy = 500f, angle = Math.toRadians(37.0).toFloat()).withMagneticSnap(2.0f)
        assertEquals(37.0f, unsnapped.angleDegrees, 0.1f)
    }

    @Test
    fun legacyLaserAndTapeToolJsonMigratesCleanlyToPen() {
        val legacyTapeJson = """{"tool":"TAPE","penColor":"#DC2626","tapeColor":"#FACC15"}"""
        val migratedTape = ToolState.fromJson(legacyTapeJson)
        assertEquals(Tool.PEN, migratedTape.tool)
        assertEquals("#DC2626", migratedTape.penColor)

        val legacyLaserJson = """{"tool":"LASER","penWidth":5.5,"laserColor":"#EF4444"}"""
        val migratedLaser = ToolState.fromJson(legacyLaserJson)
        assertEquals(Tool.PEN, migratedLaser.tool)
        assertEquals(5.5f, migratedLaser.penWidth, 0.01f)
    }

    @Test
    fun inkFilterPreservesEndpointsAndReducesDigitizerJitter() {
        val noisy = listOf(
            InkPoint(10f, 100f, 0.5f, t = 0L),
            InkPoint(20f, 104f, 0.9f, t = 12L),
            InkPoint(30f, 96f, 0.2f, t = 24L),
            InkPoint(40f, 103f, 0.8f, t = 36L),
            InkPoint(50f, 100f, 0.5f, t = 48L),
        )
        val smoothed = InkFilter.smooth(noisy)
        assertEquals(10f, smoothed.first().x, 0.001f)
        assertEquals(100f, smoothed.first().y, 0.001f)
        assertEquals(50f, smoothed.last().x, 0.001f)
        assertEquals(100f, smoothed.last().y, 0.001f)

        // 中间点的横向振幅明显低于原始抖动 (±4px)
        val midDeviations = smoothed.drop(1).dropLast(1).map { kotlin.math.abs(it.y - 100f) }
        assertTrue(midDeviations.all { it < 3.5f })
    }

    @Test
    fun strokeGeometryInsertsRoundBevelAtSharpCornerTurns() {
        // 模拟汉字「横折」90° 急折角：(0,0) -> (60,0) -> (60,60)
        val pts = listOf(
            InkPoint(0f, 0f, 0.6f, t = 0L),
            InkPoint(30f, 0f, 0.6f, t = 10L),
            InkPoint(60f, 0f, 0.6f, t = 20L),
            InkPoint(60f, 30f, 0.6f, t = 30L),
            InkPoint(60f, 60f, 0.6f, t = 40L),
        )
        val stroke = Stroke(points = pts, width = 8f, pen = PenType.BALLPOINT)
        val outline = StrokeGeometry.outline(stroke)
        // 无折角时 5 个点产生 10 个轮廓点；90° 急折角外侧扇形过渡会额外增加 2 个圆润过渡点 (= 12)
        assertEquals(12, outline.size)
        assertTrue(outline.all { !it.x.isNaN() && !it.y.isNaN() })
    }

    @Test
    fun fountainPenFlickStrokeTapersAtExit() {
        // 模拟快速撇出收锋笔画
        val pts = (0..10).map { i ->
            InkPoint(x = i * 18f, y = 0f, pressure = 0.6f, t = i * 6L)
        }
        val stroke = Stroke(points = pts, width = 6f, pen = PenType.FOUNTAIN)
        val outline = StrokeGeometry.outline(stroke)
        val midHalf = outline[5].y
        val endHalf = outline[10].y
        assertTrue("钢笔快速收笔末端半宽 ($endHalf) 应显著小于中段 ($midHalf)", endHalf < midHalf * 0.7f)
    }

    @Test
    fun noteSnippetPreviewRespectsPinLock() {
        val openNote = Note(
            title = "公开笔记",
            folder = "收件箱",
            pages = listOf(Page(width = 100, height = 100, recognizedText = "第一行手写识别内容\n第二行内容")),
            createdAt = 1L,
            updatedAt = 2L,
        )
        assertTrue(openNote.snippetPreview().contains("第一行手写识别内容"))

        val lockedNote = openNote.copy(lockHash = "locked_hash")
        assertEquals("", lockedNote.snippetPreview())
    }

    @Test
    fun drawAndHoldSmartShapeRecognitionAndDynamicStretch() {
        val wobblyH = (0..30).map { i ->
            InkPoint(i * 10f, 100f + (if (i % 2 == 0) 1.5f else -1.5f) + i * 0.1f, 0.6f)
        }
        val recognized = ShapeRecognizer.recognize(wobblyH)
        assertNotNull(recognized)
        assertEquals(ShapeRecognizer.Kind.LINE, recognized!!.kind)
        assertEquals(recognized.points.first().y, recognized.points.last().y, 0.001f)

        val stretched = ShapeRecognizer.stretch(recognized.kind, recognized.points, InkPoint(450f, 103f, 0.6f))
        assertEquals(0f, stretched.first().x, 0.01f)
        assertEquals(450f, stretched.last().x, 0.01f)
        assertEquals(stretched.first().y, stretched.last().y, 0.001f)
    }
}
