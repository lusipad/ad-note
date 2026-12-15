package com.adnote.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.LruCache
import com.adnote.model.Note
import com.adnote.pdf.PdfPageRenderer
import com.adnote.storage.NoteSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 书架首页真实缩略图缓存引擎（墨水屏高对比版）。
 *
 * - 为每篇未上锁笔记异步渲染第 1 页的高对比黑白缩略图（含底纹、PDF 原文底图与手写笔迹），持久化于 `filesDir/thumbs/<id>.png`；
 * - 配备内存 LRU 缓存，书架翻页零卡顿；
 * - PIN 锁定笔记严格跳过缩略图生成与读取，防止隐私内容泄露。
 */
object NoteThumbnailCache {

    private const val THUMB_W = 330
    private const val THUMB_MAX_H = 460

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val memoryCache = object : LruCache<String, Bitmap>(36) {}

    private fun thumbDir(context: Context): File = File(context.filesDir, "thumbs").apply { mkdirs() }

    private fun thumbFile(context: Context, noteId: String): File = File(thumbDir(context), "$noteId.png")

    fun getMemoryCached(summary: NoteSummary): Bitmap? {
        if (summary.isLocked) return null
        return memoryCache.get("${summary.id}@${summary.updatedAt}")
    }

    /**
     * 在编辑器保存笔记时后台异步刷新该笔记的首页缩略图。
     */
    fun invalidateAndRenderAsync(context: Context, note: Note) {
        val appCtx = context.applicationContext
        if (note.isLocked) {
            runCatching { thumbFile(appCtx, note.id).delete() }
            return
        }
        bgScope.launch {
            runCatching {
                val bmp = renderFirstPage(appCtx, note) ?: return@runCatching
                val out = thumbFile(appCtx, note.id)
                val tmp = File(out.parentFile, "${note.id}.tmp")
                tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
                if (!tmp.renameTo(out)) {
                    tmp.copyTo(out, overwrite = true)
                    tmp.delete()
                }
                memoryCache.put("${note.id}@${note.updatedAt}", bmp)
            }
        }
    }

    /**
     * 为书架卡片加载缩略图：优先内存 -> 磁盘缓存（若未过期） -> 实时渲染并落盘。
     */
    suspend fun loadOrRender(context: Context, summary: NoteSummary): Bitmap? {
        if (summary.isLocked) return null
        val key = "${summary.id}@${summary.updatedAt}"
        memoryCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }

        val appCtx = context.applicationContext
        return withContext(Dispatchers.IO) {
            val f = thumbFile(appCtx, summary.id)
            if (f.isFile && f.lastModified() >= summary.updatedAt) {
                BitmapFactory.decodeFile(f.absolutePath)?.also {
                    memoryCache.put(key, it)
                    return@withContext it
                }
            }
            val repo = AdNoteApp.instance.repository
            val note = repo.load(summary.id) ?: return@withContext null
            if (note.isLocked) return@withContext null
            val rendered = renderFirstPage(appCtx, note) ?: return@withContext null
            runCatching {
                f.outputStream().use { rendered.compress(Bitmap.CompressFormat.PNG, 90, it) }
            }
            memoryCache.put(key, rendered)
            rendered
        }
    }

    private fun renderFirstPage(context: Context, note: Note): Bitmap? {
        val page = note.pages.firstOrNull() ?: return null
        if (page.width <= 0 || page.height <= 0) return null

        val repo = AdNoteApp.instance.repository
        val ratio = (page.height.toFloat() / page.width.toFloat()).coerceIn(0.65f, 1.45f)
        val w = THUMB_W
        val h = (w * ratio).toInt().coerceAtMost(THUMB_MAX_H)

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)

        val scale = w.toFloat() / page.width.toFloat()
        val assets = BitmapAssets(repo.getNoteDir(note.id))
        val renderer = PageRenderer(assets, forExport = false)

        var pdfBg: Bitmap? = null
        if (note.isPdf) {
            val pdfFile = repo.getPdfFile(note)
            if (pdfFile != null && pdfFile.isFile) {
                runCatching {
                    PdfPageRenderer(pdfFile).use { pdf ->
                        pdfBg = pdf.renderThumbnail(0, w, (w.toLong() * page.height / page.width).toInt())
                    }
                }
            }
        }

        canvas.save()
        canvas.scale(scale, scale)
        // 缩略图缩小倍数较大，适当加粗笔画视觉下限保证字迹清晰可辨
        renderer.drawPage(canvas, page, pdfBg, minLine = 1.25f / scale)
        canvas.restore()
        pdfBg?.recycle()
        return bmp
    }

    private inline fun <R> PdfPageRenderer.use(block: (PdfPageRenderer) -> R): R {
        return try {
            block(this)
        } finally {
            runCatching { close() }
        }
    }
}
