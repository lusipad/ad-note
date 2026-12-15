package com.adnote.model

import kotlinx.serialization.Serializable

@Serializable
enum class PageTemplate(
    val displayName: String,
    val category: String = "常规"
) {
    BLANK("空白", "常规"),
    RULED("横线·中", "横线"),
    RULED_WIDE("横线·宽", "横线"),
    RULED_NARROW("横线·窄", "横线"),
    GRID("方格·中", "方格"),
    GRID_LARGE("方格·大", "方格"),
    GRID_SMALL("方格·密", "方格"),
    DOT("点阵·中", "点阵"),
    DOT_DENSE("点阵·密", "点阵"),
    TIANZI("田字格", "练字"),
    MIZI("米字格", "练字"),
    PINYIN("拼音四线格", "专业"),
    MUSIC("音乐五线谱", "专业"),
    CORNELL("康奈尔", "常规"),
    TODO("待办清单", "常规"),
    ENGINEERING("坐标纸", "方格"),
    ISOMETRIC("等距点阵", "点阵"),
    MANUSCRIPT("作文稿纸", "练字");

    companion object {
        val CATEGORIES = listOf("全部", "常规", "横线", "方格", "点阵", "练字", "专业")

        fun fromName(name: String?): PageTemplate {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: BLANK
        }

        fun inCategory(category: String): List<PageTemplate> =
            if (category == "全部") entries else entries.filter { it.category == category }
    }
}

object PaperPresets {
    val WHITE = PaperTone("#FFFFFF", "纯白", isDark = false)
    val CREAM = PaperTone("#FBF8F1", "暖白", isDark = false)
    val KRAFT = PaperTone("#F0EAE1", "牛皮", isDark = false)
    val MINT = PaperTone("#EEF5EC", "护眼绿", isDark = false)
    val SKY = PaperTone("#EEF3F9", "淡蓝", isDark = false)
    // 保留旧常量仅用于旧 JSON 数据与单元测试向后兼容，不在墨水屏选择器中暴露暗黑纸张
    val DARK = PaperTone("#1E1E20", "暗黑", isDark = true)
    val BLACKBOARD = PaperTone("#1F3A30", "黑板", isDark = true)

    val ALL = listOf(WHITE, CREAM, KRAFT, MINT, SKY, DARK, BLACKBOARD)

    /** 面向用户可选的清爽浅色纸张（墨水屏端一律原生纯白渲染，导出到电脑 Obsidian SVG 时保留暖白等纸感）。 */
    val SELECTABLE = listOf(WHITE, CREAM, KRAFT)

    fun find(hex: String?): PaperTone {
        return ALL.firstOrNull { it.hex.equals(hex, ignoreCase = true) } ?: WHITE
    }
}

data class PaperTone(
    val hex: String,
    val displayName: String,
    val isDark: Boolean = false
)

object PenPresets {
    val BLACK = PenStyle("#000000", "墨黑")
    val GREY = PenStyle("#4B5563", "炭灰")
    val RED = PenStyle("#DC2626", "批注红")
    val BLUE = PenStyle("#1E3A8A", "商务蓝")
    val GREEN = PenStyle("#047857", "森林绿")
    val PURPLE = PenStyle("#6D28D9", "紫")
    val ORANGE = PenStyle("#EA580C", "橙")
    val BROWN = PenStyle("#78350F", "棕")
    val WHITE = PenStyle("#F9FAFB", "白")

    /** 墨水屏端精选的 5 种实用语义墨色（屏端高对比黑白灰显示，同步到 Obsidian SVG/导出 PDF 呈现对应彩色批注）。 */
    val CORE_INKS = listOf(BLACK, GREY, RED, BLUE, GREEN)

    val ALL = listOf(BLACK, BLUE, RED, GREEN, GREY, PURPLE, ORANGE, BROWN, WHITE)

    /** 荧光笔颜色（墨水屏端统一为正片叠底银灰高亮带，导出到 Obsidian SVG/PDF 呈现彩色荧光）。 */
    val HIGHLIGHTERS = listOf(
        PenStyle("#FACC15", "荧光黄"),
        PenStyle("#4ADE80", "荧光绿"),
        PenStyle("#60A5FA", "荧光蓝"),
        PenStyle("#F472B6", "荧光粉"),
    )

    const val WIDTH_ULTRA_FINE = 1.6f
    const val WIDTH_FINE = 2.4f
    const val WIDTH_MEDIUM = 3.6f
    const val WIDTH_BOLD = 5.5f
    const val WIDTH_EXTRA_BOLD = 8.5f

    const val WIDTH_MIN = 1.0f
    const val WIDTH_MAX = 24.0f

    const val HIGHLIGHTER_WIDTH = 18f

    /** 墨水屏零滑杆离散笔宽档位（点按即选，告别拖动滑杆闪屏）。 */
    val DISCRETE_WIDTHS = listOf(
        WidthOption(1.6f, "极细 1.6"),
        WidthOption(2.4f, "细 2.4"),
        WidthOption(3.6f, "中 3.6"),
        WidthOption(5.5f, "粗 5.5"),
        WidthOption(8.5f, "特粗 8.5"),
    )

    val HIGHLIGHTER_WIDTHS = listOf(
        WidthOption(14f, "窄 14"),
        WidthOption(20f, "中 20"),
        WidthOption(28f, "宽 28"),
    )

    val WIDTHS = listOf(
        WidthOption(2.0f, "细 (2.0)"),
        WidthOption(3.5f, "中 (3.5)"),
        WidthOption(6.0f, "粗 (6.0)")
    )
}

data class PenStyle(
    val hex: String,
    val displayName: String
)

data class WidthOption(
    val width: Float,
    val displayName: String
)
