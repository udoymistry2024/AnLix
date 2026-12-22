package com.anlix.shell.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import com.anlix.shell.R

/**
 * Utility object for showing custom dark-themed anchored popup menus across all Activities.
 *
 * The popup appears directly below the anchor view, right-aligned to the anchor's right edge
 * (or clamped to screen bounds), with a compact, adaptive width that fits the content perfectly.
 *
 * Long menus can group actions into collapsible [Item.Section]s: the menu
 * then opens as a short list of categories, tapping one expands it in
 * place (the popup grows, capped by `maxHeightFraction`, scrolling past
 * that), and which sections were left open is remembered for the next
 * time the same menu opens ([MenuSectionState]).
 */
object MenuHelper {

    /** Represents a single menu entry. Use [Divider] for visual separators. */
    sealed class Item {
        data class Action(
            @DrawableRes val icon: Int?,
            val title: String,
            val subtitle: String? = null,
            val badge: String? = null,
            /** Non-null renders a checkbox at the row's right edge (tick when true). */
            val checked: Boolean? = null,
            val destructive: Boolean = false,
            val enabled: Boolean = true,
            val onClick: () -> Unit
        ) : Item()

        /**
         * A collapsible category: header row with a chevron; its [items]
         * stay hidden until the header is tapped. Expansion is remembered
         * per menu title + section title for the life of the process.
         */
        data class Section(
            @DrawableRes val icon: Int?,
            val title: String,
            val items: List<Action>,
            val initiallyExpanded: Boolean = false
        ) : Item()

        /** Visual horizontal divider between item groups. */
        object Divider : Item()
    }

    /**
     * Displays a custom dark-themed anchored popup menu attached to [anchor].
     *
     * @param context   Activity or Fragment context
     * @param anchor    The view to anchor the popup to (e.g. three-dot button)
     * @param title     Optional section header shown above all items
     * @param items     List of [Item.Action], [Item.Section] and/or [Item.Divider]
     * @param maxHeightFraction Cap the popup at this fraction of the screen
     *        height (content scrolls past it). Null = nearly full screen.
     */
    fun show(
        context: Context,
        anchor: View,
        title: String? = null,
        items: List<Item>,
        maxHeightFraction: Float? = null
    ) {
        val inflater = LayoutInflater.from(context)
        val popupView = inflater.inflate(R.layout.layout_popup_menu, null)
        val displayMetrics = context.resources.displayMetrics
        val density = displayMetrics.density
        val statePrefix = title ?: "menu"

        // ── Optional title ────────────────────────────────────────────────────
        val tvTitle      = popupView.findViewById<TextView>(R.id.tv_popup_title)
        val dividerTitle = popupView.findViewById<View>(R.id.divider_popup_title)
        if (!title.isNullOrBlank()) {
            tvTitle.text = title.uppercase()
            tvTitle.visibility = View.VISIBLE
            dividerTitle.visibility = View.VISIBLE
        }

        // ── Menu items ────────────────────────────────────────────────────────
        val container = popupView.findViewById<LinearLayout>(R.id.container_popup_items)
        var popupRef: PopupWindow? = null
        var relayout: () -> Unit = {}
        // Every action/section row, for width measuring (hidden ones too,
        // so expanding a section never makes the menu jump sideways).
        val measureRows = mutableListOf<Pair<View, Boolean>>()

        fun addDivider(parent: LinearLayout) {
            val divider = View(context).apply {
                val dp1 = (1 * density).toInt()
                val v4  = (4 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp1
                ).also { it.setMargins(0, v4, 0, v4) }
                setBackgroundColor(0xFF30363D.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            parent.addView(divider)
        }

        fun bindRowChrome(
            row: View,
            icon: Int?,
            label: String,
            subtitle: String?,
            badge: String?,
            checked: Boolean?,
            destructive: Boolean,
            enabled: Boolean,
            bold: Boolean
        ) {
            val ivIcon = row.findViewById<ImageView>(R.id.iv_popup_item_icon)
            if (icon != null) {
                ivIcon.setImageResource(icon)
                val tint = when {
                    !enabled    -> 0xFF484F58.toInt()
                    destructive -> 0xFFFF7B72.toInt()
                    else        -> 0xFF8B949E.toInt()
                }
                ivIcon.setColorFilter(tint)
                ivIcon.visibility = View.VISIBLE
            } else {
                ivIcon.visibility = View.GONE
            }

            val tvLabel = row.findViewById<TextView>(R.id.tv_popup_item_title)
            tvLabel.text = label
            if (bold) tvLabel.setTypeface(tvLabel.typeface, Typeface.BOLD)
            tvLabel.setTextColor(
                when {
                    !enabled    -> 0xFF484F58.toInt()
                    destructive -> 0xFFFF7B72.toInt()
                    else        -> 0xFFE6EDF3.toInt()
                }
            )

            val tvSub = row.findViewById<TextView>(R.id.tv_popup_item_subtitle)
            if (!subtitle.isNullOrBlank()) {
                tvSub.text = subtitle
                tvSub.visibility = View.VISIBLE
            }

            val tvBadge = row.findViewById<TextView>(R.id.tv_popup_item_badge)
            if (checked != null) {
                tvBadge.text = if (checked) "✓" else ""
                tvBadge.gravity = Gravity.CENTER
                tvBadge.setTextColor(0xFF0D1117.toInt())
                tvBadge.setBackgroundResource(
                    if (checked) R.drawable.bg_checkbox_on
                    else R.drawable.bg_checkbox_off
                )
                tvBadge.layoutParams = tvBadge.layoutParams.apply {
                    width = (20 * density).toInt()
                    height = (20 * density).toInt()
                }
                tvBadge.visibility = View.VISIBLE
            } else if (!badge.isNullOrBlank()) {
                tvBadge.text = badge
                tvBadge.visibility = View.VISIBLE
            }
        }

        fun addAction(item: Item.Action, parent: LinearLayout, indentDp: Int) {
            val row = inflater.inflate(R.layout.item_popup_menu_row, parent, false)
            if (indentDp > 0) {
                row.setPadding(
                    row.paddingLeft + (indentDp * density).toInt(),
                    row.paddingTop, row.paddingRight, row.paddingBottom
                )
            }
            bindRowChrome(
                row, item.icon, item.title, item.subtitle, item.badge,
                item.checked, item.destructive, item.enabled, bold = false
            )
            row.tag = item
            if (!item.enabled) {
                row.isClickable = false
                row.isFocusable = false
                row.alpha = 0.45f
            } else {
                row.setOnClickListener {
                    popupRef?.dismiss()
                    item.onClick()
                }
            }
            measureRows.add(row to (item.icon != null))
            parent.addView(row)
        }

        fun addSection(section: Item.Section, parent: LinearLayout) {
            val key = "$statePrefix/${section.title}"
            var expanded = MenuSectionState.isExpanded(key, section.initiallyExpanded)

            val header = inflater.inflate(R.layout.item_popup_menu_row, parent, false)
            bindRowChrome(
                header, section.icon, section.title, null,
                badge = if (expanded) "▾" else "▸",
                checked = null, destructive = false, enabled = true, bold = true
            )
            val chevron = header.findViewById<TextView>(R.id.tv_popup_item_badge)
            chevron.setTextColor(0xFF8B949E.toInt())
            chevron.textSize = 15f
            header.contentDescription =
                "${section.title}, ${if (expanded) "expanded" else "collapsed"}"
            measureRows.add(header to (section.icon != null))
            parent.addView(header)

            val childContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                visibility = if (expanded) View.VISIBLE else View.GONE
            }
            parent.addView(childContainer)
            section.items.forEach { addAction(it, childContainer, indentDp = 18) }

            header.setOnClickListener {
                expanded = MenuSectionState.toggle(key, section.initiallyExpanded)
                childContainer.visibility =
                    if (expanded) View.VISIBLE else View.GONE
                chevron.text = if (expanded) "▾" else "▸"
                header.contentDescription =
                    "${section.title}, ${if (expanded) "expanded" else "collapsed"}"
                relayout()
            }
        }

        for (item in items) {
            when (item) {
                is Item.Divider -> addDivider(container)
                is Item.Action -> addAction(item, container, indentDp = 0)
                is Item.Section -> addSection(item, container)
            }
        }

        // ── Calculate compact, natural width ──────────────────────────────────
        var maxContentWidth = 0
        val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

        for ((row, hasIcon) in measureRows) {
            val tvLabel = row.findViewById<TextView>(R.id.tv_popup_item_title)
            tvLabel.measure(unspec, unspec)
            var rowW = tvLabel.measuredWidth.toFloat()

            val tvSub = row.findViewById<TextView>(R.id.tv_popup_item_subtitle)
            if (tvSub.visibility == View.VISIBLE) {
                tvSub.measure(unspec, unspec)
                rowW = maxOf(rowW, tvSub.measuredWidth.toFloat())
            }

            val tvBadge = row.findViewById<TextView>(R.id.tv_popup_item_badge)
            if (tvBadge.visibility == View.VISIBLE) {
                tvBadge.measure(unspec, unspec)
                rowW += tvBadge.measuredWidth + (8 * density)
            }

            if (hasIcon) {
                rowW += (18 + 12) * density
            }

            // Row padding (14dp * 2) + indent allowance + margins + breathing room
            rowW += (28 + 18 + 8 + 8) * density

            if (rowW.toInt() > maxContentWidth) {
                maxContentWidth = rowW.toInt()
            }
        }

        if (tvTitle.visibility == View.VISIBLE) {
            tvTitle.measure(unspec, unspec)
            val titleW = tvTitle.measuredWidth + (32 * density).toInt()
            if (titleW > maxContentWidth) {
                maxContentWidth = titleW
            }
        }

        // Keep width compact and natural: min 168dp, max 250dp
        val minMenuWidth = (168 * density).toInt()
        val maxMenuWidth = (250 * density).toInt()
        val finalWidth = maxContentWidth.coerceIn(minMenuWidth, maxMenuWidth)

        // Cap the height (fraction of screen when asked) and scroll the
        // content past it, so a long/expanded menu stays reachable.
        val screenCap = displayMetrics.heightPixels - (12 * density).toInt()
        val maxPopupHeight = if (maxHeightFraction != null) {
            minOf(screenCap, (displayMetrics.heightPixels * maxHeightFraction).toInt())
        } else {
            screenCap
        }
        fun measuredHeight(): Int {
            popupView.measure(
                View.MeasureSpec.makeMeasureSpec(finalWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            return popupView.measuredHeight
        }
        val popupContent = ScrollView(context).apply {
            isFillViewport = true
            addView(popupView)
        }
        val popupHeight = minOf(measuredHeight(), maxPopupHeight)

        // ── Construct PopupWindow with exact pixel width ──────────────────────
        val popup = PopupWindow(
            popupContent,
            finalWidth,
            popupHeight,
            true  // focusable — dismisses on back or outside touch
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 16f * density
            animationStyle = R.style.PopupMenuAnimation
        }
        popupRef = popup

        // ── Calculate Anchor and Screen Coordinates ───────────────────────────
        val screenWidth = displayMetrics.widthPixels
        val screenHeight = displayMetrics.heightPixels
        val screenMargin = (6 * density).toInt()

        val anchorLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)
        val anchorX = anchorLoc[0]
        val anchorY = anchorLoc[1]
        val anchorW = anchor.width
        val anchorH = anchor.height

        // Right-align popup to anchor's right edge by default:
        // popup's right edge = anchorX + anchorW
        // Therefore popup's left (X) = anchorX + anchorW - finalWidth
        var popupX = anchorX + anchorW - finalWidth

        // Clamp to screen edges:
        if (popupX + finalWidth > screenWidth - screenMargin) {
            popupX = screenWidth - screenMargin - finalWidth
        }
        if (popupX < screenMargin) {
            popupX = screenMargin
        }

        // Y position: directly below the anchor view
        val gap = (4 * density).toInt()
        var popupY = anchorY + anchorH + gap

        if (popupY + popupHeight > screenHeight - screenMargin && anchorY - popupHeight - gap >= screenMargin) {
            // Flip above the anchor if it doesn't fit below
            popupY = anchorY - popupHeight - gap
        }
        popupY = popupY.coerceIn(screenMargin, (screenHeight - screenMargin - popupHeight).coerceAtLeast(screenMargin))

        // Expanding/collapsing a section resizes the popup in place.
        relayout = {
            val newHeight = minOf(measuredHeight(), maxPopupHeight)
            val newY = popupY.coerceIn(
                screenMargin,
                (screenHeight - screenMargin - newHeight).coerceAtLeast(screenMargin)
            )
            popup.update(popupX, newY, finalWidth, newHeight)
        }

        // popupX is an absolute screen coordinate, so use LEFT, not START:
        // in RTL locales START resolves to the right edge and mirrors the menu.
        popup.showAtLocation(anchor, Gravity.TOP or Gravity.LEFT, popupX, popupY)
    }

    /**
     * Fallback overload when anchor view is not directly available.
     * Anchors to decorView or top of screen.
     */
    fun show(
        context: Context,
        title: String? = null,
        items: List<Item>
    ) {
        val activity = context as? android.app.Activity
        val decor = activity?.window?.decorView
        if (decor != null) {
            show(context, decor, title, items)
        }
    }
}

/**
 * Remembers which [MenuHelper.Item.Section]s were left expanded, keyed by
 * "<menu title>/<section title>", for the life of the process. Pure logic
 * so it is unit-testable without Android views.
 */
object MenuSectionState {
    private val expandedByKey = mutableMapOf<String, Boolean>()

    fun isExpanded(key: String, default: Boolean): Boolean =
        expandedByKey[key] ?: default

    fun setExpanded(key: String, expanded: Boolean) {
        expandedByKey[key] = expanded
    }

    /** Flips the stored state (starting from [default]); returns the new state. */
    fun toggle(key: String, default: Boolean): Boolean {
        val next = !isExpanded(key, default)
        expandedByKey[key] = next
        return next
    }

    fun clear() = expandedByKey.clear()
}
