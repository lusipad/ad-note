package com.adnote.ui

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 人性化相对时间格式化器（纯 JVM，供书架卡片、继续书写横幅、笔记速切器共用）。
 */
object TimeFormatter {

    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 60 * MINUTE_MS

    fun formatRelative(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val diff = nowMs - timestampMs
        if (diff >= -MINUTE_MS && diff < MINUTE_MS) return "刚刚"
        if (diff in MINUTE_MS until HOUR_MS) {
            val mins = diff / MINUTE_MS
            return "$mins 分钟前"
        }

        val locale = Locale.getDefault()
        val target = Calendar.getInstance().apply { timeInMillis = timestampMs }
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }

        val sameYear = target.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        val sameDay = sameYear && target.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
        if (sameDay) {
            return "今天 ${SimpleDateFormat("HH:mm", locale).format(Date(timestampMs))}"
        }

        val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = target.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
            target.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR)
        if (isYesterday) {
            return "昨天 ${SimpleDateFormat("HH:mm", locale).format(Date(timestampMs))}"
        }

        val pattern = if (sameYear) "MM-dd" else "yyyy-MM-dd"
        return SimpleDateFormat(pattern, locale).format(Date(timestampMs))
    }
}
