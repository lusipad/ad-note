package com.adnote.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * OneNote 风格的快捷标记（Note Tags）与日期时间戳模板（纯 JVM）。
 */
object NoteStamps {

    data class Stamp(
        val id: String,
        val icon: String,
        val label: String,
        val template: String,
        val defaultColor: String = "#09090B",
    )

    val PRESETS: List<Stamp> = listOf(
        Stamp("todo", "☐", "待办事项", "☐ ", "#09090B"),
        Stamp("important", "★", "重点标记", "★ ", "#DC2626"),
        Stamp("question", "?", "疑问待查", "? ", "#1E3A8A"),
        Stamp("key", "!", "核心结论", "! ", "#EA580C"),
        Stamp("idea", "◆", "灵感记录", "◆ ", "#047857"),
    )

    fun dateStamp(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    fun dateTimeStamp(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(nowMs))

    /**
     * 切换文字框开头的待办复选框前缀（☐ ↔ ☑），保留前导空白与正文；
     * 若首字符并非复选框则返回 null。
     */
    fun toggleChecklistPrefix(text: String): String? {
        val idx = text.indexOfFirst { !it.isWhitespace() }
        if (idx < 0) return null
        val toggled = when (text[idx]) {
            '☐' -> '☑'
            '☑' -> '☐'
            else -> return null
        }
        return buildString(text.length) {
            append(text, 0, idx)
            append(toggled)
            append(text, idx + 1, text.length)
        }
    }
}
