package com.diriktv.sidekick.ui

import androidx.activity.ComponentDialog
import androidx.activity.addCallback
import android.content.Context
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.diriktv.sidekick.R

/**
 * A side panel that slides in from the right, used for every menu in the app
 * (player settings, quality, app settings). Pages can be pushed for sub-menus; Back pops.
 */
class OptionSheet(private val context: Context) {

    data class Item(
        val label: String,
        val sub: String? = null,
        val value: String? = null,
        val icon: Int? = null,
        val checked: Boolean = false,
        val submenu: Boolean = false,
        /** Sweep a band of light across the label while something is in progress. */
        val shimmer: Boolean = false,
        /** Draw [sub] at this size (a preview of a text size). */
        val subSizeSp: Float? = null,
        /** Typeface for the label (previewing a font). */
        val labelFont: android.graphics.Typeface? = null,
        val action: (OptionSheet) -> Unit,
    )

    class Page(
        val title: String,
        val eyebrow: String? = null,
        val subtitle: String? = null,
        /** Opens on the ticked row, for a choice. Off where a tick only means done. */
        val startAtChecked: Boolean = true,
        val items: () -> List<Item>,
    )

    companion object {
        /** A two-choice confirmation; the safe option (Cancel) is focused first. */
        fun confirm(
            context: Context,
            title: String,
            subtitle: String,
            confirmLabel: String,
            icon: Int,
            onConfirm: () -> Unit,
        ) {
            val sheet = OptionSheet(context)
            sheet.show(Page(title, eyebrow = context.getString(R.string.confirm_eyebrow), subtitle = subtitle) {
                listOf(
                    Item(context.getString(R.string.cancel), icon = R.drawable.ic_close) { it.dismiss() }, // first, so it has focus
                    Item(confirmLabel, icon = icon) { it.dismiss(); onConfirm() },
                )
            })
        }
    }

    private val dialog = ComponentDialog(context, R.style.KickSheet)
    @android.annotation.SuppressLint("InflateParams") // a dialog's content: it has no parent yet
    private val root = LayoutInflater.from(context).inflate(R.layout.sheet_options, null)
    private val panel: View = root.findViewById(R.id.panel)
    private val itemsView: LinearLayout = root.findViewById(R.id.items)
    private val stack = ArrayList<Page>()
    /** For each page under the top one, the row that opened the page above it. */
    private val openedFrom = ArrayList<Int>()
    private var closing = false
    private val downKeys = HashSet<Int>()

    var onDismiss: (() -> Unit)? = null

    init {
        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.setOnKeyListener { _, keyCode, event ->
            // Ignore the key-up of the press that opened the sheet.
            if (event.action == KeyEvent.ACTION_DOWN) downKeys += keyCode
            else if (keyCode !in downKeys) return@setOnKeyListener true
            else downKeys -= keyCode
            when (keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    if (event.action == KeyEvent.ACTION_UP) dismiss()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    // Left goes back a level, like a breadcrumb.
                    if (event.action == KeyEvent.ACTION_UP && stack.size > 1) back()
                    stack.size > 1
                }
                else -> false
            }
        }
        dialog.onBackPressedDispatcher.addCallback(dialog) { back() }
        dialog.setOnDismissListener { onDismiss?.invoke() }
    }

    val isShowing get() = dialog.isShowing

    fun show(page: Page) {
        downKeys.clear()
        stack.clear()
        openedFrom.clear()
        stack.add(page)
        render(focusChecked = true)
        dialog.show()
        panel.translationX = context.dp(360).toFloat()
        panel.alpha = 0f
        panel.animate().translationX(0f).alpha(1f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
    }

    fun push(page: Page) {
        openedFrom.add(focusedRow())
        stack.add(page)
        render(focusChecked = true, slideFrom = 1)
    }

    fun back() {
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            render(focusRow = openedFrom.removeAt(openedFrom.size - 1), slideFrom = -1)
        } else {
            dismiss()
        }
    }

    /** Re-draw the current page, keeping focus on the same row. */
    fun refresh() {
        val focused = focusedRow()
        render()
        itemsView.getChildAt(focused)?.requestFocus()
    }

    private fun focusedRow() = itemsView.findFocus()?.let { itemsView.indexOfChild(it) } ?: -1

    fun dismiss() {
        if (closing || !dialog.isShowing) return
        closing = true
        panel.animate().translationX(context.dp(360).toFloat()).alpha(0f).setDuration(160).withEndAction {
            closing = false
            runCatching { dialog.dismiss() }
        }.start()
    }

    private fun render(focusChecked: Boolean = false, focusRow: Int = -1, slideFrom: Int = 0) {
        val page = stack.last()
        root.findViewById<TextView>(R.id.title).text = page.title
        root.findViewById<TextView>(R.id.eyebrow).apply {
            text = (page.eyebrow ?: stack.getOrNull(stack.size - 2)?.title)?.let { Fmt.caps(context, it) }.orEmpty()
            setVisible(text.isNotEmpty())
        }
        root.findViewById<TextView>(R.id.subtitle).apply { text = page.subtitle.orEmpty(); setVisible(!page.subtitle.isNullOrEmpty()) }
        root.findViewById<TextView>(R.id.footer).text = context.getString(if (stack.size > 1) R.string.sheet_back else R.string.sheet_close)

        itemsView.removeAllViews()
        var toFocus: View? = null
        for (item in page.items()) {
            val row = LayoutInflater.from(context).inflate(R.layout.item_option, itemsView, false)
            row.findViewById<ShimmerTextView>(R.id.label).apply {
                text = item.label
                shimmer = item.shimmer
                item.labelFont?.let { typeface = it }
            }
            row.findViewById<TextView>(R.id.sub).apply {
                text = item.sub.orEmpty()
                setVisible(!item.sub.isNullOrEmpty())
                item.subSizeSp?.let { textSize = it; setPadding(0, context.dp(2), 0, 0) }
            }
            row.findViewById<TextView>(R.id.value).apply { text = item.value.orEmpty(); setVisible(!item.value.isNullOrEmpty()) }
            row.findViewById<ImageView>(R.id.icon).apply {
                if (item.icon != null) setImageResource(item.icon) else visibility = View.GONE
            }
            row.findViewById<ImageView>(R.id.trail).apply {
                when {
                    item.checked -> setImageResource(R.drawable.ic_check)
                    item.submenu -> setImageResource(R.drawable.ic_chevron)
                    else -> visibility = View.INVISIBLE
                }
            }
            row.setOnClickListener { item.action(this) }
            itemsView.addView(row)
            if (toFocus == null && focusChecked && page.startAtChecked && item.checked) toFocus = row
        }
        (toFocus ?: itemsView.getChildAt(focusRow) ?: itemsView.getChildAt(0))?.requestFocus()
        if (slideFrom != 0) {
            itemsView.translationX = context.dp(40) * slideFrom.toFloat()
            itemsView.alpha = 0f
            itemsView.animate().translationX(0f).alpha(1f).setDuration(160).start()
        }
    }
}
