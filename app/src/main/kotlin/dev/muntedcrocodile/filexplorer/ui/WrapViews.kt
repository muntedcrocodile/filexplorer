package dev.muntedcrocodile.filexplorer.ui

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.muntedcrocodile.filexplorer.R
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.workspace.*

internal fun Context.dp(value: Int) = (resources.displayMetrics.density * value).toInt()
internal fun Context.color(id: Int) = getColor(id)
internal fun Context.label(value: String = "", size: Float = 11f, tone: Int = R.color.wrap_fg) = TextView(this).apply {
    text = value; textSize = size; typeface = Typeface.MONOSPACE; setTextColor(color(tone))
    setPadding(dp(6), dp(3), dp(6), dp(3)); setHorizontallyScrolling(false)
}
internal fun Context.control(value: String, action: () -> Unit) = Button(this).apply {
    text = value; textSize = 10f; typeface = Typeface.MONOSPACE
    minimumWidth = 0; minimumHeight = dp(32); minWidth = 0; minHeight = dp(32)
    setBackgroundResource(R.drawable.wrap_button)
    setPadding(dp(6), 0, dp(6), 0); setTextColor(color(R.color.wrap_fg))
    setOnClickListener { action() }
}
internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.line() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
internal fun ViewGroup.full(view: View, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
internal fun LinearLayout.weight(view: View) = addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

/** Native wrapping toolbar: the approved reference has wrapping chrome, never a horizontal scroller. */
internal class WrapFlow(context: Context) : ViewGroup(context) {
    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec); val available = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        var x = 0; var y = paddingTop; var row = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i); if (child.visibility == GONE) continue
            child.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && x + child.measuredWidth > available) { y += row; x = 0; row = 0 }
            x += child.measuredWidth; row = maxOf(row, child.measuredHeight)
        }
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(y + row + paddingBottom, heightMeasureSpec))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var x = paddingLeft; var y = paddingTop; var row = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i); if (child.visibility == GONE) continue
            if (x > paddingLeft && x + child.measuredWidth > r - l - paddingRight) { y += row; x = paddingLeft; row = 0 }
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            x += child.measuredWidth; row = maxOf(row, child.measuredHeight)
        }
    }
}
internal class DirectoryRows(private val context: Context,
    private val activate: (ListingRow) -> Unit, private val select: (ListingRow, Boolean) -> Unit,
    private val inspect: (DirectoryEntry) -> Unit) : BaseAdapter() {
    private var rows: List<ListingRow> = emptyList()
    private var tab: WorkspaceTab? = null
    private var settings = ViewSettings()
    fun update(next: List<ListingRow>, nextTab: WorkspaceTab, nextSettings: ViewSettings) {
        if (rows == next && tab == nextTab && settings == nextSettings) return
        rows = next; tab = nextTab; settings = nextSettings; notifyDataSetChanged()
    }
    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()
    private class Holder(val root: LinearLayout, val check: CheckBox, val text: TextView, val meta: TextView, val info: Button)
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val holder = convertView?.tag as? Holder ?: run {
            val root = context.line(); val check = CheckBox(context).apply { contentDescription = "Select object"; minimumWidth = 0; minWidth = 0 }
            val text = context.label(size = 11f); val meta = context.label(size = 10f, tone = R.color.wrap_muted)
            val content = context.column().apply { full(text); full(meta) }
            val info = context.control("⋮") {}
            root.addView(check, LinearLayout.LayoutParams(context.dp(32), ViewGroup.LayoutParams.WRAP_CONTENT))
            root.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(info, LinearLayout.LayoutParams(context.dp(32), ViewGroup.LayoutParams.WRAP_CONTENT))
            Holder(root, check, text, meta, info).also { root.tag = it }
        }
        val row = getItem(position)
        holder.check.setOnCheckedChangeListener(null)
        when (row) {
            is ListingRow.Parent -> {
                holder.check.visibility = View.GONE; holder.info.visibility = View.GONE
                holder.text.text = "../"; holder.text.setTextColor(context.color(R.color.wrap_accent))
                holder.meta.text = when (val p = row.navigation) { is ParentNavigation.Available -> "Parent · ${displayIdentity(p.location)}"; is ParentNavigation.Boundary -> "${p.kind}: ${p.reason}" }
                holder.root.setBackgroundColor(context.color(R.color.wrap_panel))
                holder.root.setOnClickListener { activate(row) }; holder.text.setOnClickListener { activate(row) }
                holder.root.contentDescription = "Parent navigation only. ${holder.meta.text}"
            }
            is ListingRow.Item -> {
                val entry = row.entry; val selected = tab?.isSelected(entry) == true
                val stale = tab?.selected?.any { it.source.location == entry.location && !selected } == true
                holder.check.visibility = View.VISIBLE; holder.info.visibility = View.VISIBLE; holder.check.isChecked = selected
                holder.check.contentDescription = "Select ${visible(entry.rawName)}"
                holder.check.setOnCheckedChangeListener { _, checked -> select(row, checked) }
                val type = entry.metadata.type.valueOrNull()
                holder.text.text = visible(entry.rawName) + when (type) {
                    EntryType.DIRECTORY -> "/"
                    EntryType.SYMBOLIC_LINK -> " → ${metadata(entry.metadata.symlinkTarget, ::visible)}"
                    else -> ""
                }
                holder.text.setTextColor(context.color(when (type) { EntryType.DIRECTORY -> R.color.wrap_accent; EntryType.SYMBOLIC_LINK -> R.color.wrap_warn; else -> R.color.wrap_fg }))
                holder.meta.text = (if (stale) "STALE/UNVERIFIED SELECTION · " else "") + settings.fields.filter { it != ListingField.NAME }
                    .joinToString(" · ") { "${it.name.lowercase()}: ${fieldText(entry, it, settings)}" }
                holder.root.setBackgroundColor(context.color(if (selected) R.color.wrap_selection else R.color.wrap_bg))
                holder.root.setOnClickListener { activate(row) }; holder.text.setOnClickListener { activate(row) }
                holder.info.contentDescription = "Details for ${visible(entry.rawName)}"
                holder.info.setOnClickListener { inspect(entry) }
                holder.root.contentDescription = "${holder.text.text}. ${holder.meta.text}"
            }
        }
        holder.meta.visibility = View.VISIBLE
        return holder.root
    }
}
internal class TextRows<T>(private val context: Context, private val describe: (T) -> String, private val click: (T) -> Unit) : BaseAdapter() {
    private var items: List<T> = emptyList()
    fun update(next: List<T>) { if (items != next) { items = next; notifyDataSetChanged() } }
    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = (convertView as? TextView ?: context.label()).apply {
        val shown = getItem(position)
        text = describe(shown); setBackgroundColor(context.color(R.color.wrap_panel)); setOnClickListener { click(shown) }
    }
}
