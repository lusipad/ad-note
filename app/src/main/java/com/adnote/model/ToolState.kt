package com.adnote.model

import kotlinx.serialization.Serializable
import kotlin.math.abs

/** 编辑器核心工具（精简聚焦，支持 OneNote 风格垂直空间插入/收缩工具）。 */
@Serializable
enum class Tool { PEN, HIGHLIGHTER, ERASER, LASSO, SHAPE, TEXT, SPACE }

/** 橡皮擦模式。 */
@Serializable
enum class EraserMode(val displayName: String) {
    PARTIAL("局部擦除"),
    STROKE("整笔擦除"),
}

/** 橡皮大小：页面像素半径，采用墨水屏友好的 5 档离散预设。 */
object EraserSizes {
    const val MIN = 4f
    const val MAX = 80f
    const val DEFAULT = 18f

    val PRESETS = listOf(8f, 14f, 22f, 34f, 52f)
    val LABELS = listOf("极小", "小", "中", "大", "特大")

    fun clamp(radius: Float): Float = radius.coerceIn(MIN, MAX)
}

/** 常用画笔快捷预设槽位 */
@Serializable
data class PenPreset(
    val tool: Tool = Tool.PEN,
    val penType: PenType = PenType.FOUNTAIN,
    val color: String = PenPresets.BLACK.hex,
    val width: Float = PenPresets.WIDTH_FINE,
    val name: String = "1",
)

/** 工具栏停靠位置模式（避手设计） */
@Serializable
enum class DockPosition(val displayName: String) {
    TOP("顶部极简栏"),
    LEFT("左侧避手栏"),
    RIGHT("右侧避手栏"),
}

/**
 * 编辑器工具栏状态，以 JSON 持久化。
 */
@Serializable
data class ToolState(
    val tool: Tool = Tool.PEN,
    val penType: PenType = PenType.FOUNTAIN,
    val penColor: String = PenPresets.BLACK.hex,
    val penWidth: Float = PenPresets.WIDTH_MEDIUM,
    val highlighterColor: String = PenPresets.HIGHLIGHTERS.first().hex,
    val highlighterWidth: Float = PenPresets.HIGHLIGHTER_WIDTH,
    val eraserMode: EraserMode = EraserMode.PARTIAL,
    val eraserRadius: Float = EraserSizes.DEFAULT,
    val textSize: Float = 40f,
    val textColor: String = PenPresets.BLACK.hex,
    val recentPenColors: List<String> = listOf(
        PenPresets.BLACK.hex, PenPresets.GREY.hex, PenPresets.RED.hex, PenPresets.BLUE.hex,
    ),
    val presets: List<PenPreset> = listOf(
        PenPreset(tool = Tool.PEN, penType = PenType.FOUNTAIN, color = PenPresets.BLACK.hex, width = PenPresets.WIDTH_FINE, name = "1"),
        PenPreset(tool = Tool.PEN, penType = PenType.BALLPOINT, color = PenPresets.RED.hex, width = PenPresets.WIDTH_MEDIUM, name = "2"),
        PenPreset(tool = Tool.HIGHLIGHTER, penType = PenType.HIGHLIGHTER, color = PenPresets.HIGHLIGHTERS.first().hex, width = PenPresets.HIGHLIGHTER_WIDTH, name = "3"),
    ),
    val dockPosition: DockPosition = DockPosition.TOP,
) {
    fun activePresetIndex(): Int? {
        val currentTool = tool
        return presets.indexOfFirst { p ->
            if (p.tool != currentTool) return@indexOfFirst false
            if (currentTool == Tool.HIGHLIGHTER) {
                p.color.equals(highlighterColor, ignoreCase = true) &&
                    abs(p.width - highlighterWidth) < 0.5f
            } else if (currentTool == Tool.PEN) {
                p.penType == penType &&
                    p.color.equals(penColor, ignoreCase = true) &&
                    abs(p.width - penWidth) < 0.5f
            } else {
                false
            }
        }.takeIf { it >= 0 }
    }

    fun applyPreset(preset: PenPreset): ToolState {
        return if (preset.tool == Tool.HIGHLIGHTER) {
            copy(
                tool = Tool.HIGHLIGHTER,
                highlighterColor = preset.color,
                highlighterWidth = preset.width,
            )
        } else {
            copy(
                tool = Tool.PEN,
                penType = preset.penType,
                penColor = preset.color,
                penWidth = preset.width,
            )
        }
    }

    fun savePreset(index: Int): ToolState {
        if (index !in presets.indices) return this
        val current = if (tool == Tool.HIGHLIGHTER) {
            PenPreset(
                tool = Tool.HIGHLIGHTER,
                penType = PenType.HIGHLIGHTER,
                color = highlighterColor,
                width = highlighterWidth,
                name = "${index + 1}",
            )
        } else {
            PenPreset(
                tool = Tool.PEN,
                penType = penType,
                color = penColor,
                width = penWidth,
                name = "${index + 1}",
            )
        }
        val list = presets.toMutableList()
        list[index] = current
        return copy(presets = list)
    }

    val activePen: PenType get() = if (tool == Tool.HIGHLIGHTER) PenType.HIGHLIGHTER else penType
    val activeColor: String get() = if (tool == Tool.HIGHLIGHTER) highlighterColor else penColor
    val activeWidth: Float get() = if (tool == Tool.HIGHLIGHTER) highlighterWidth else penWidth

    fun newStroke(points: List<InkPoint>): Stroke =
        Stroke(points = points, width = activeWidth, color = activeColor, pen = activePen)

    fun withPenColor(hex: String): ToolState {
        val recent = (listOf(hex) + recentPenColors.filterNot { it.equals(hex, ignoreCase = true) })
            .take(MAX_RECENT)
        return copy(penColor = hex, recentPenColors = recent)
    }

    /** 兼容旧版暗色纸张自动互换黑白墨水逻辑。 */
    fun adaptToPaper(isDarkPaper: Boolean): ToolState = when {
        isDarkPaper && penColor.equals(PenPresets.BLACK.hex, ignoreCase = true) ->
            copy(penColor = PenPresets.WHITE.hex)
        !isDarkPaper && penColor.equals(PenPresets.WHITE.hex, ignoreCase = true) ->
            copy(penColor = PenPresets.BLACK.hex)
        else -> this
    }

    companion object {
        const val MAX_RECENT = 5

        fun fromJson(json: String?): ToolState {
            if (json.isNullOrBlank()) return ToolState()
            // 平滑兼容已移除的 LASER / TAPE 旧枚举存档，不丢失用户的画笔与预设配置
            val migrated = json
                .replace("\"LASER\"", "\"PEN\"")
                .replace("\"TAPE\"", "\"PEN\"")
            return runCatching { NoteJson.decodeFromString(serializer(), migrated) }.getOrNull() ?: ToolState()
        }

        fun toJson(state: ToolState): String = NoteJson.encodeToString(serializer(), state)
    }
}

/** 笔身按键按下时书写的效果（标准触控通道；文石固件侧键固定为橡皮）。 */
@Serializable
enum class StylusButtonAction(val displayName: String) {
    ERASER("橡皮擦"),
    LASSO("套索选择"),
    HIGHLIGHTER("荧光笔"),
    NONE("不处理（照常书写）"),
}
