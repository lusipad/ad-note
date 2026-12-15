package com.adnote.ui

import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.adnote.R
import com.adnote.model.Page

/**
 * 底部可折叠横向页面导航条适配器（对标 OneNote / GoodNotes 快速页签条）。
 *
 * 采用程序化轻量卡片布局（约 76dp x 54dp），零位图开销、零动画残影，
 * 支持单指秒切页面与长按快速管理页面（书签 / 插入 / 复制 / 删除）。
 */
class PageStripAdapter(
    private val onSelectPage: (Int) -> Unit,
    private val onLongPressPage: (Int) -> Unit,
) : RecyclerView.Adapter<PageStripAdapter.VH>() {

    class VH(
        val root: LinearLayout,
        val tvPageNum: TextView,
        val tvBookmarkStar: TextView,
        val tvSubtitle: TextView,
    ) : RecyclerView.ViewHolder(root)

    private var pages: List<Page> = emptyList()
    private var currentIndex: Int = 0

    fun submit(pages: List<Page>, currentIndex: Int) {
        this.pages = pages
        this.currentIndex = currentIndex
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = pages.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d).toInt()

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = RecyclerView.LayoutParams(dp(76f), dp(54f)).apply {
                marginEnd = dp(6f)
            }
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            isClickable = true
            isFocusable = true
        }

        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val tvPageNum = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val tvBookmarkStar = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            text = "★"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }

        topRow.addView(tvPageNum)
        topRow.addView(tvBookmarkStar)

        val tvSubtitle = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(3f)
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        card.addView(topRow)
        card.addView(tvSubtitle)

        return VH(card, tvPageNum, tvBookmarkStar, tvSubtitle)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val page = pages[position]
        val isActive = position == currentIndex
        val ctx = holder.root.context

        holder.root.setBackgroundResource(
            if (isActive) R.drawable.bg_page_strip_card_active else R.drawable.bg_page_strip_card
        )
        holder.root.isSelected = isActive

        holder.tvPageNum.text = "P.${position + 1}"
        holder.tvPageNum.setTextColor(
            ContextCompat.getColor(ctx, if (isActive) R.color.text_primary else R.color.text_secondary)
        )

        val bookmark = page.bookmark?.trim()?.takeIf { it.isNotEmpty() }
        holder.tvBookmarkStar.visibility = if (bookmark != null) ViewGroup.VISIBLE else ViewGroup.GONE

        holder.tvSubtitle.text = when {
            bookmark != null -> bookmark
            page.strokes.isNotEmpty() -> "${page.strokes.size} 笔"
            page.texts.isNotEmpty() -> "${page.texts.size} 文字"
            page.images.isNotEmpty() -> "${page.images.size} 图片"
            else -> shortTemplateName(page.template.displayName)
        }
        holder.tvSubtitle.setTextColor(
            ContextCompat.getColor(ctx, if (isActive) R.color.text_secondary else R.color.text_tertiary)
        )

        holder.root.contentDescription = buildString {
            append("第 ${position + 1} 页")
            if (bookmark != null) append("，书签 $bookmark")
            if (isActive) append("（当前页）")
        }

        holder.root.setOnClickListener {
            holder.bindingAdapterPosition.takeIf { it >= 0 }?.let(onSelectPage)
        }
        holder.root.setOnLongClickListener {
            holder.bindingAdapterPosition.takeIf { it >= 0 }?.let(onLongPressPage)
            true
        }
    }

    private fun shortTemplateName(displayName: String): String {
        val dot = displayName.indexOf('·')
        return if (dot > 0) displayName.substring(0, dot) else displayName
    }
}
