package com.adnote.model

/**
 * OneNote 风格的笔记内全文搜索与「查找标记」（Find Tags）汇总引擎（纯 JVM）。
 */
object InNoteSearch {

    private const val DEFAULT_SNIPPET_WINDOW = 56
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val TAG_DEFINITIONS: List<Pair<String, String>> = listOf(
        "☐" to "待办",
        "☑" to "已完成",
        "★" to "重点",
        "?" to "疑问",
        "!" to "关键",
        "◆" to "灵感",
    )

    enum class MatchSource(val label: String) {
        BOOKMARK("书签"),
        TEXT_BOX("文字框"),
        OCR("手写识别"),
        MARKDOWN("备注"),
    }

    data class PageMatch(
        val pageIndex: Int,
        val pageId: String?,
        val source: MatchSource,
        val snippet: String,
    )

    data class TagEntry(
        val pageIndex: Int,
        val pageId: String,
        val tagIcon: String,
        val tagLabel: String,
        val text: String,
        val textBoxId: String? = null,
    )

    fun search(note: Note, query: String): List<PageMatch> {
        val needle = normalizeSingleLine(query)
        if (needle.isEmpty()) return emptyList()

        val results = ArrayList<PageMatch>()
        note.pages.forEachIndexed { pageIndex, page ->
            page.bookmark?.takeIf { it.isNotBlank() }?.let { bookmark ->
                findSnippet(bookmark, needle)?.let { snippet ->
                    results += PageMatch(pageIndex, page.id, MatchSource.BOOKMARK, snippet)
                }
            }
            for (box in page.texts) {
                findSnippet(box.text, needle)?.let { snippet ->
                    results += PageMatch(pageIndex, page.id, MatchSource.TEXT_BOX, snippet)
                }
            }
            page.recognizedText?.takeIf { it.isNotBlank() }?.let { ocr ->
                findSnippet(ocr, needle)?.let { snippet ->
                    results += PageMatch(pageIndex, page.id, MatchSource.OCR, snippet)
                }
            }
        }

        note.userMarkdown?.takeIf { it.isNotBlank() }?.let { md ->
            findSnippet(md, needle)?.let { snippet ->
                results += PageMatch(-1, null, MatchSource.MARKDOWN, snippet)
            }
        }

        return results
    }

    fun findTags(note: Note): List<TagEntry> {
        val results = ArrayList<TagEntry>()
        note.pages.forEachIndexed { pageIndex, page ->
            for (box in page.texts) {
                collectTagsFromText(
                    raw = box.text,
                    pageIndex = pageIndex,
                    pageId = page.id,
                    textBoxId = box.id,
                    out = results,
                )
            }
            page.recognizedText?.takeIf { it.isNotBlank() }?.let { ocr ->
                collectTagsFromText(
                    raw = ocr,
                    pageIndex = pageIndex,
                    pageId = page.id,
                    textBoxId = null,
                    out = results,
                )
            }
        }

        note.userMarkdown?.takeIf { it.isNotBlank() }?.let { md ->
            collectTagsFromText(
                raw = md,
                pageIndex = -1,
                pageId = "",
                textBoxId = null,
                out = results,
            )
        }

        return results
    }

    private fun collectTagsFromText(
        raw: String,
        pageIndex: Int,
        pageId: String,
        textBoxId: String?,
        out: MutableList<TagEntry>,
    ) {
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            // 排除 Markdown 图片/嵌入语法（例如 ![alt](url) 或 ![[page-001.svg]]）
            if (trimmed.startsWith("![")) continue

            val matched = TAG_DEFINITIONS.firstOrNull { (icon, _) -> trimmed.startsWith(icon) }
                ?: continue
            val (icon, label) = matched
            val body = trimmed.removePrefix(icon).trim().ifEmpty { label }
            out += TagEntry(
                pageIndex = pageIndex,
                pageId = pageId,
                tagIcon = icon,
                tagLabel = label,
                text = body,
                textBoxId = textBoxId,
            )
        }
    }

    private fun normalizeSingleLine(raw: String): String =
        raw.replace(WHITESPACE_REGEX, " ").trim()

    private fun findSnippet(raw: String, normalizedNeedle: String, windowSize: Int = DEFAULT_SNIPPET_WINDOW): String? {
        val singleLine = normalizeSingleLine(raw)
        if (singleLine.isEmpty()) return null
        val matchIdx = singleLine.indexOf(normalizedNeedle, ignoreCase = true)
        if (matchIdx < 0) return null

        if (singleLine.length <= windowSize) return singleLine

        val halfLead = ((windowSize - normalizedNeedle.length) / 2).coerceAtLeast(10)
        var start = (matchIdx - halfLead).coerceAtLeast(0)
        var end = (start + windowSize).coerceAtMost(singleLine.length)
        if (end - start < windowSize && start > 0) {
            start = (end - windowSize).coerceAtLeast(0)
        }

        return buildString {
            if (start > 0) append('…')
            append(singleLine, start, end)
            if (end < singleLine.length) append('…')
        }
    }
}
