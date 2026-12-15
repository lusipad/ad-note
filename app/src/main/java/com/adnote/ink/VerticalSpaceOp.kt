package com.adnote.ink

import com.adnote.model.ImageItem
import com.adnote.model.Page
import com.adnote.model.Stroke
import com.adnote.model.TapeMask
import com.adnote.model.TextBox
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * OneNote 风格的「插入 / 收缩垂直空间」纯几何操作（纯 JVM，无 Android 依赖）。
 *
 * 在页面 [splitY] 水平分割线以下的所有内容（笔画、文字框、图片、遮挡胶带）整体向下推移或向上收紧：
 * - 向下插入空间（deltaY > 0）时，若内容接近页底则自动延展页面高度；
 * - 向上收缩空间（deltaY < 0）时，自动按上方未移动内容的底部边界钳制位移，防止挤压重叠。
 */
object VerticalSpaceOp {

    private const val DEFAULT_UPPER_BOTTOM = 12f
    private const val MIN_GAP = 16f
    private const val EXTEND_THRESHOLD = 80f
    private const val EXTEND_PADDING = 120f
    private const val MAX_PAGE_HEIGHT = 20000

    data class Result(
        val page: Page,
        val appliedDeltaY: Float,
        val movedCount: Int,
    )

    fun shift(
        page: Page,
        splitY: Float,
        deltaY: Float,
        minPageHeight: Int = page.height,
    ): Result {
        if (abs(deltaY) < 1f) return Result(page, 0f, 0)

        val moveStroke = BooleanArray(page.strokes.size) { i ->
            shouldMoveStroke(page.strokes[i], splitY)
        }
        val moveText = BooleanArray(page.texts.size) { i ->
            page.texts[i].y >= splitY
        }
        val moveImage = BooleanArray(page.images.size) { i ->
            page.images[i].y >= splitY
        }
        val moveTape = BooleanArray(page.tapes.size) { i ->
            page.tapes[i].y >= splitY
        }

        val movedCount = moveStroke.count { it } +
            moveText.count { it } +
            moveImage.count { it } +
            moveTape.count { it }

        if (movedCount == 0) return Result(page, 0f, 0)

        val appliedDeltaY = if (deltaY < 0f) {
            var upperBottomY = DEFAULT_UPPER_BOTTOM
            var lowerTopY = Float.MAX_VALUE

            page.strokes.forEachIndexed { i, stroke ->
                if (stroke.points.isEmpty()) return@forEachIndexed
                if (moveStroke[i]) {
                    lowerTopY = min(lowerTopY, strokeTopY(stroke))
                } else {
                    upperBottomY = max(upperBottomY, strokeBottomY(stroke))
                }
            }
            page.texts.forEachIndexed { i, box ->
                if (moveText[i]) {
                    lowerTopY = min(lowerTopY, box.y)
                } else {
                    upperBottomY = max(upperBottomY, TextLayout.bounds(box, page.width)[3])
                }
            }
            page.images.forEachIndexed { i, img ->
                if (moveImage[i]) {
                    lowerTopY = min(lowerTopY, img.y)
                } else {
                    upperBottomY = max(upperBottomY, img.y + img.height)
                }
            }
            page.tapes.forEachIndexed { i, tape ->
                if (moveTape[i]) {
                    lowerTopY = min(lowerTopY, tape.y)
                } else {
                    upperBottomY = max(upperBottomY, tape.y + tape.height)
                }
            }

            val minAllowedTop = upperBottomY + MIN_GAP
            if (lowerTopY > minAllowedTop) {
                deltaY.coerceAtLeast(minAllowedTop - lowerTopY).coerceAtMost(0f)
            } else {
                0f
            }
        } else {
            deltaY
        }

        if (abs(appliedDeltaY) < 1f) return Result(page, 0f, 0)

        val newStrokes = page.strokes.mapIndexed { i, s ->
            if (moveStroke[i]) s.copy(points = s.points.map { p -> p.copy(y = p.y + appliedDeltaY) }) else s
        }
        val newTexts = page.texts.mapIndexed { i, t ->
            if (moveText[i]) t.copy(y = t.y + appliedDeltaY) else t
        }
        val newImages = page.images.mapIndexed { i, img ->
            if (moveImage[i]) img.copy(y = img.y + appliedDeltaY) else img
        }
        val newTapes = page.tapes.mapIndexed { i, tape ->
            if (moveTape[i]) tape.copy(y = tape.y + appliedDeltaY) else tape
        }

        val maxBottomY = computeMaxBottomY(page.width, newStrokes, newTexts, newImages, newTapes)
        val minAllowedHeight = max(page.height, minPageHeight)
        val newHeight = if (maxBottomY + EXTEND_THRESHOLD > minAllowedHeight) {
            ceil(maxBottomY + EXTEND_PADDING).toInt().coerceAtMost(max(minAllowedHeight, MAX_PAGE_HEIGHT))
        } else {
            minAllowedHeight
        }

        val updatedPage = page.copy(
            height = newHeight,
            strokes = newStrokes,
            texts = newTexts,
            images = newImages,
            tapes = newTapes,
        )
        return Result(updatedPage, appliedDeltaY, movedCount)
    }

    private fun shouldMoveStroke(stroke: Stroke, splitY: Float): Boolean {
        if (stroke.points.isEmpty()) return false
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (p in stroke.points) {
            if (p.y < minY) minY = p.y
            if (p.y > maxY) maxY = p.y
        }
        if (minY >= splitY) return true
        if (maxY < splitY) return false
        // 跨越分割线的笔画：按垂直中点判断，避免撕裂上方行
        return (minY + maxY) * 0.5f >= splitY
    }

    private fun strokeTopY(stroke: Stroke): Float =
        stroke.points.minOf { it.y } - stroke.width * 0.5f

    private fun strokeBottomY(stroke: Stroke): Float =
        stroke.points.maxOf { it.y } + stroke.width * 0.5f

    private fun computeMaxBottomY(
        pageWidth: Int,
        strokes: List<Stroke>,
        texts: List<TextBox>,
        images: List<ImageItem>,
        tapes: List<TapeMask>,
    ): Float {
        var maxY = 0f
        for (s in strokes) {
            if (s.points.isNotEmpty()) {
                maxY = max(maxY, strokeBottomY(s))
            }
        }
        for (t in texts) {
            maxY = max(maxY, TextLayout.bounds(t, pageWidth)[3])
        }
        for (img in images) {
            maxY = max(maxY, img.y + img.height)
        }
        for (tape in tapes) {
            maxY = max(maxY, tape.y + tape.height)
        }
        return maxY
    }
}
