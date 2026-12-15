package com.adnote.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.adnote.R
import com.adnote.model.PageTemplate
import com.adnote.model.PaperPresets

/**
 * 底纹 + 导出纸色选择器（墨水屏高对比精简版）。
 * - 隐藏破坏墨水屏阅读体验的暗黑/黑板纸底，仅保留清爽导出底色（墨水屏本机统一纯白无噪点渲染）；
 * - 加大缩略图尺寸与选中态对比度，单点即选。
 */
class TemplatePicker(
    private val context: Context,
    private val categoryContainer: LinearLayout,
    private val templateContainer: LinearLayout,
    private val colorContainer: LinearLayout,
    initialTemplate: PageTemplate,
    initialColor: String,
) {
    var selectedTemplate: PageTemplate = initialTemplate
        private set
    var selectedColor: String = PaperPresets.find(initialColor).let {
        if (it.isDark) PaperPresets.WHITE.hex else it.hex
    }
        private set

    private var selectedCategory: String =
        initialTemplate.category.takeIf { it in PageTemplate.CATEGORIES } ?: "全部"

    private val density = context.resources.displayMetrics.density
    private val thumbW = (74 * density).toInt()
    private val thumbH = thumbW * 4 / 3
    private val thumbs = HashMap<String, Bitmap>()

    init {
        refreshCategories()
        refreshTemplates()
        refreshColors()
    }

    private fun refreshCategories() {
        categoryContainer.removeAllViews()
        PageTemplate.CATEGORIES.forEach { cat ->
            categoryContainer.addView(Chips.text(context, cat, cat == selectedCategory) {
                selectedCategory = cat
                refreshCategories()
                refreshTemplates()
            })
        }
    }

    private fun refreshTemplates() {
        templateContainer.removeAllViews()
        PageTemplate.inCategory(selectedCategory).forEach { template ->
            templateContainer.addView(templateCard(template, template == selectedTemplate))
        }
    }

    private fun refreshColors() {
        colorContainer.removeAllViews()
        colorContainer.visibility = View.VISIBLE
        PaperPresets.SELECTABLE.forEach { tone ->
            val label = if (tone == PaperPresets.WHITE) "纯白" else "${tone.displayName} (导出色)"
            colorContainer.addView(
                Chips.text(context, label, tone.hex.equals(selectedColor, true)) {
                    selectedColor = tone.hex
                    refreshColors()
                }
            )
        }
    }

    private fun templateCard(template: PageTemplate, selected: Boolean): LinearLayout {
        val pad = (8 * density).toInt()
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (10 * density).toInt() }
            setBackgroundResource(if (selected) R.drawable.bg_tool_selected else R.drawable.bg_button_secondary)

            addView(ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(thumbW, thumbH)
                setImageBitmap(thumbnail(template))
                scaleType = ImageView.ScaleType.FIT_XY
            })
            addView(TextView(context).apply {
                text = template.displayName
                textSize = 12f
                paint.isFakeBoldText = selected
                setTextColor(context.getColor(R.color.text_primary))
                gravity = Gravity.CENTER
                setPadding(0, (6 * density).toInt(), 0, 0)
            })
            contentDescription = template.displayName
            setOnClickListener {
                selectedTemplate = template
                refreshTemplates()
            }
        }
    }

    private fun thumbnail(template: PageTemplate): Bitmap = thumbs.getOrPut(template.name) {
        val bmp = Bitmap.createBitmap(thumbW, thumbH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val scale = thumbW / PAGE_W.toFloat()
        canvas.scale(scale, thumbH / PAGE_H.toFloat())
        PageTemplateRenderer.render(canvas, template, PaperPresets.WHITE.hex, PAGE_W, PAGE_H, minLine = 1.2f / scale)
        bmp
    }

    companion object {
        private const val PAGE_W = 1404
        private const val PAGE_H = 1872
    }
}
