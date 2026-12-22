package com.anlix.shell.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.button.MaterialButton
import com.anlix.shell.R

/**
 * The one shared AnLix dialog. Every popup in the app — Settings
 * confirmations, Add-a-key, Storage & USB, errors, JS alert/confirm/prompt,
 * install/uninstall confirmations — goes through this component instead of
 * the stock Android/Material AlertDialog, so they all share the Settings
 * design system: rounded card, app colours and Inter typography, tidy
 * padding, inset input fields, and buttons that stack vertically instead
 * of clipping when their labels are long.
 *
 * Long bodies (error logs, key lists, system-check output) scroll inside
 * the card; the title and buttons stay pinned and on-screen on small and
 * landscape displays alike. Sizing rules live in [DialogSizing].
 */
class CustomDialog private constructor(
    private val context: Context,
    private val builder: Builder
) {
    private var dialog: Dialog? = null

    fun show(): Dialog {
        val dlg = Dialog(context, R.style.Theme_AnLix_CustomDialog)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val inflater = LayoutInflater.from(context)
        val view = inflater.inflate(R.layout.layout_custom_dialog, null)

        // Window background transparent so the rounded card corners render properly
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setDimAmount(0.62f)
        // Keep the card (and its buttons) reachable above the keyboard
        // when the dialog holds a text input.
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        // Icon Badge
        val iconContainer = view.findViewById<FrameLayout>(R.id.dialog_icon_container)
        val ivIcon = view.findViewById<ImageView>(R.id.dialog_icon)
        if (builder.icon != null) {
            ivIcon.setImageResource(builder.icon!!)
            val tint = builder.iconTint ?: ContextCompat.getColor(context, R.color.accent_green)
            ivIcon.setColorFilter(tint)
            // Calculate a 13% opacity version of the tint for the circular background
            val bgTint = (tint and 0x00FFFFFF) or 0x22000000
            iconContainer.backgroundTintList = ColorStateList.valueOf(bgTint)
            iconContainer.visibility = View.VISIBLE
        } else {
            iconContainer.visibility = View.GONE
        }

        // Title
        val tvTitle = view.findViewById<TextView>(R.id.dialog_title)
        if (!builder.title.isNullOrBlank()) {
            tvTitle.text = builder.title
            tvTitle.visibility = View.VISIBLE
        } else {
            tvTitle.visibility = View.GONE
        }

        // Message Description
        val tvMsg = view.findViewById<TextView>(R.id.dialog_message)
        if (!builder.message.isNullOrBlank()) {
            tvMsg.text = builder.message
            tvMsg.visibility = View.VISIBLE
        } else {
            tvMsg.visibility = View.GONE
        }

        // Custom View Container (e.g. for inputs or progress indicators)
        val customContainer = view.findViewById<FrameLayout>(R.id.dialog_custom_container)
        if (builder.customView != null) {
            val cv = builder.customView!!
            (cv.parent as? ViewGroup)?.removeView(cv)
            customContainer.addView(
                cv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            customContainer.visibility = View.VISIBLE
        } else {
            customContainer.visibility = View.GONE
        }

        // Tappable item rows (volume picker, authorized keys, colour scheme…)
        val itemsContainer = view.findViewById<LinearLayout>(R.id.dialog_items_container)
        if (!builder.items.isNullOrEmpty()) {
            builder.items!!.forEachIndexed { index, label ->
                itemsContainer.addView(itemRow(label, index == builder.checkedItemIndex) {
                    dlg.dismiss()
                    builder.itemAction?.invoke(index)
                })
            }
            itemsContainer.visibility = View.VISIBLE
        } else {
            itemsContainer.visibility = View.GONE
        }

        // Positive Button (Primary action)
        val btnPos = view.findViewById<MaterialButton>(R.id.btn_dialog_positive)
        if (builder.positiveText != null) {
            btnPos.text = builder.positiveText
            if (builder.positiveDestructive) {
                btnPos.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(context, R.color.accent_red))
                btnPos.setTextColor(ContextCompat.getColor(context, R.color.terminal_bg))
            }
            btnPos.setOnClickListener {
                val shouldDismiss = builder.positiveActionWithResult?.invoke() ?: run {
                    builder.positiveAction?.invoke()
                    true
                }
                if (shouldDismiss) {
                    dlg.dismiss()
                }
            }
            btnPos.visibility = View.VISIBLE
        } else {
            btnPos.visibility = View.GONE
        }

        // Negative Button (secondary action; red only when destructive)
        val btnNeg = view.findViewById<MaterialButton>(R.id.btn_dialog_negative)
        if (builder.negativeText != null) {
            btnNeg.text = builder.negativeText
            if (builder.negativeDestructive) {
                btnNeg.setTextColor(ContextCompat.getColor(context, R.color.accent_red))
                btnNeg.strokeColor =
                    ColorStateList.valueOf(ContextCompat.getColor(context, R.color.accent_red))
            }
            btnNeg.setOnClickListener {
                dlg.dismiss()
                builder.negativeAction?.invoke()
            }
            btnNeg.visibility = View.VISIBLE
        } else {
            btnNeg.visibility = View.GONE
        }

        // Neutral Button (Cancel action, placed on far left)
        val btnNeu = view.findViewById<MaterialButton>(R.id.btn_dialog_neutral)
        if (builder.neutralText != null) {
            btnNeu.text = builder.neutralText
            btnNeu.setOnClickListener {
                val shouldDismiss = builder.neutralActionWithResult?.invoke() ?: run {
                    builder.neutralAction?.invoke()
                    true
                }
                if (shouldDismiss) {
                    dlg.dismiss()
                }
            }
            btnNeu.visibility = View.VISIBLE
        } else {
            btnNeu.visibility = View.GONE
        }

        // Sizing: capped card width, scrollable body capped so the whole
        // card fits the display, buttons stacked when they cannot share a row.
        val dm = context.resources.displayMetrics
        val density = dm.density
        val screenWidthDp = (dm.widthPixels / density).toInt()
        val screenHeightDp = (dm.heightPixels / density).toInt()
        val widthDp = DialogSizing.widthDp(screenWidthDp)

        val visibleButtons = listOf(btnPos, btnNeg, btnNeu).filter { it.visibility == View.VISIBLE }
        val stack = DialogSizing.shouldStackButtons(
            visibleButtons.map { it.text.toString() },
            widthDp
        )
        if (stack) stackButtons(view, btnPos, btnNeg, btnNeu)
        if (visibleButtons.isEmpty()) {
            view.findViewById<View>(R.id.dialog_button_container).visibility = View.GONE
        }

        val bodyScroll = view.findViewById<DialogScrollView>(R.id.dialog_body_scroll)
        bodyScroll.maxHeightPx = (
            DialogSizing.bodyMaxHeightDp(
                screenHeightDp = screenHeightDp,
                hasIcon = builder.icon != null,
                hasTitle = !builder.title.isNullOrBlank(),
                buttonRows = when {
                    visibleButtons.isEmpty() -> 0
                    stack -> visibleButtons.size
                    else -> 1
                }
            ) * density
            ).toInt()

        dlg.setContentView(view)
        dlg.setCancelable(builder.cancelable)
        // Back/outside-touch dismissal only; button clicks dismiss without
        // cancelling, so callers can tell "no choice made" apart.
        builder.cancelAction?.let { action -> dlg.setOnCancelListener { action() } }
        dlg.setCanceledOnTouchOutside(builder.cancelable)

        dlg.window?.setLayout(
            (widthDp * density).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dlg.window?.setGravity(Gravity.CENTER)

        dlg.show()
        this.dialog = dlg
        return dlg
    }

    /** One tappable row inside the dialog body, Settings-row styled. */
    private fun itemRow(label: String, checked: Boolean, onClick: () -> Unit): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            val ripple = TypedValue()
            context.theme.resolveAttribute(
                android.R.attr.selectableItemBackground, ripple, true
            )
            setBackgroundResource(ripple.resourceId)
            setOnClickListener { onClick() }
        }
        val labelView = TextView(context).apply {
            text = label
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 14.5f
            typeface = ResourcesCompat.getFont(context, R.font.inter_regular)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        row.addView(labelView)
        if (checked) {
            row.addView(TextView(context).apply {
                text = "✓"
                setTextColor(ContextCompat.getColor(context, R.color.accent_green))
                textSize = 16f
                typeface = ResourcesCompat.getFont(context, R.font.inter_bold)
                setPadding(dp(12), 0, dp(2), 0)
            })
        }
        return row
    }

    /**
     * Long labels (or three buttons on a narrow phone) go full-width,
     * primary first, instead of squeezing/clipping in one row.
     */
    private fun stackButtons(
        root: View,
        btnPos: MaterialButton,
        btnNeg: MaterialButton,
        btnNeu: MaterialButton
    ) {
        val container = root.findViewById<LinearLayout>(R.id.dialog_button_container)
        val density = context.resources.displayMetrics.density
        container.orientation = LinearLayout.VERTICAL
        container.gravity = Gravity.CENTER_HORIZONTAL
        root.findViewById<View>(R.id.dialog_button_spacer).visibility = View.GONE

        val ordered = listOf(btnPos, btnNeg, btnNeu)
            .filter { it.visibility == View.VISIBLE }
        ordered.forEach { container.removeView(it) }
        ordered.forEachIndexed { index, button ->
            button.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (44 * density).toInt()
            ).apply {
                if (index > 0) topMargin = (8 * density).toInt()
                marginEnd = 0
            }
            container.addView(button)
        }
    }

    class Builder(private val context: Context) {
        var icon: Int? = null
        var iconTint: Int? = null
        var title: String? = null
        var message: String? = null
        var customView: View? = null
        var items: List<String>? = null
        var checkedItemIndex: Int = -1
        var itemAction: ((Int) -> Unit)? = null
        var positiveText: String? = null
        var positiveAction: (() -> Unit)? = null
        var positiveActionWithResult: (() -> Boolean)? = null
        var positiveDestructive: Boolean = false
        var negativeText: String? = null
        var negativeAction: (() -> Unit)? = null
        var negativeDestructive: Boolean = false
        var neutralText: String? = null
        var neutralAction: (() -> Unit)? = null
        var neutralActionWithResult: (() -> Boolean)? = null
        var cancelable: Boolean = true
        var cancelAction: (() -> Unit)? = null

        fun setIcon(@DrawableRes iconRes: Int, tint: Int? = null) = apply {
            this.icon = iconRes
            this.iconTint = tint
        }
        fun setTitle(title: String) = apply { this.title = title }
        fun setMessage(message: String) = apply { this.message = message }
        fun setView(view: View) = apply { this.customView = view }

        /** Tappable rows; tapping one dismisses the dialog, then calls [action]. */
        fun setItems(items: List<String>, action: (Int) -> Unit) = apply {
            this.items = items
            this.checkedItemIndex = -1
            this.itemAction = action
        }

        /** Like [setItems], with a check mark beside [checkedIndex]. */
        fun setSingleChoiceItems(
            items: List<String>,
            checkedIndex: Int,
            action: (Int) -> Unit
        ) = apply {
            this.items = items
            this.checkedItemIndex = checkedIndex
            this.itemAction = action
        }

        fun setPositiveButton(text: String, destructive: Boolean = false, action: (() -> Unit)? = null) = apply {
            this.positiveText = text
            this.positiveDestructive = destructive
            this.positiveAction = action
            this.positiveActionWithResult = null
        }
        fun setPositiveButtonWithResult(text: String, destructive: Boolean = false, action: () -> Boolean) = apply {
            this.positiveText = text
            this.positiveDestructive = destructive
            this.positiveActionWithResult = action
            this.positiveAction = null
        }
        fun setNegativeButton(text: String, destructive: Boolean = false, action: (() -> Unit)? = null) = apply {
            this.negativeText = text
            this.negativeDestructive = destructive
            this.negativeAction = action
        }
        fun setNeutralButton(text: String, action: (() -> Unit)? = null) = apply {
            this.neutralText = text
            this.neutralAction = action
            this.neutralActionWithResult = null
        }
        /** Neutral button that may keep the dialog open (return false). */
        fun setNeutralButtonWithResult(text: String, action: () -> Boolean) = apply {
            this.neutralText = text
            this.neutralActionWithResult = action
            this.neutralAction = null
        }
        fun setCancelable(cancelable: Boolean) = apply { this.cancelable = cancelable }
        fun setOnCancelListener(action: () -> Unit) = apply { this.cancelAction = action }

        fun show(): Dialog = CustomDialog(context, this).show()
    }

    companion object {
        /**
         * The shared dialog text field: inset rounded box with proper
         * padding, so input text never touches the card edge (the old
         * stock EditText in a Material dialog sat flush against it).
         * Pass the result to [Builder.setView] and read its text from the
         * positive-button action.
         */
        fun createInput(
            context: Context,
            hint: String = "",
            initialText: String = "",
            multiline: Boolean = false,
            monospace: Boolean = false
        ): EditText {
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()
            return EditText(context).apply {
                this.hint = hint
                setText(initialText)
                setSelection(text.length)
                background = ContextCompat.getDrawable(context, R.drawable.bg_dialog_input)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setHintTextColor(ContextCompat.getColor(context, R.color.text_hint))
                textSize = 14f
                typeface = if (monospace) {
                    Typeface.MONOSPACE
                } else {
                    ResourcesCompat.getFont(context, R.font.inter_regular)
                }
                inputType = if (multiline) {
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                if (multiline) {
                    minLines = 2
                    maxLines = 5
                    gravity = Gravity.TOP or Gravity.START
                } else {
                    setSingleLine(true)
                }
            }
        }

        /**
         * The shared dialog list (search results, git changes, command
         * palette…): AnLix colours/typography, hairline dividers and a
         * ripple, instead of the stock grey `simple_list_item_1` rows.
         * Pair with [createListAdapter]; pass the result inside a custom
         * view to [Builder.setView].
         */
        fun createList(context: Context, heightDp: Int = 300): ListView {
            val density = context.resources.displayMetrics.density
            return ListView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (heightDp * density).toInt()
                )
                divider = ColorDrawable(
                    ContextCompat.getColor(context, R.color.border_color)
                )
                dividerHeight = (1 * density).toInt().coerceAtLeast(1)
                setBackgroundColor(Color.TRANSPARENT)
                isVerticalScrollBarEnabled = true
                // The dialog body itself scrolls; the list must win touch
                // drags that start on it so results stay scrollable.
                setOnTouchListener { v, event ->
                    if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    false
                }
            }
        }

        /** Adapter rendering [labels] as styled AnLix dialog rows. */
        fun createListAdapter(
            context: Context,
            labels: List<String>,
            monospace: Boolean = false
        ): ArrayAdapter<String> {
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()
            return object : ArrayAdapter<String>(
                context, android.R.layout.simple_list_item_1, labels
            ) {
                override fun getView(
                    position: Int,
                    convertView: View?,
                    parent: ViewGroup
                ): View {
                    val row = (convertView as? TextView) ?: TextView(context)
                    row.text = getItem(position)
                    row.setTextColor(
                        ContextCompat.getColor(context, R.color.text_primary)
                    )
                    row.textSize = 13.5f
                    row.typeface = if (monospace) {
                        Typeface.MONOSPACE
                    } else {
                        ResourcesCompat.getFont(context, R.font.inter_regular)
                    }
                    row.setPadding(dp(12), dp(11), dp(12), dp(11))
                    row.minimumHeight = dp(48)
                    row.gravity = Gravity.CENTER_VERTICAL
                    val ripple = TypedValue()
                    context.theme.resolveAttribute(
                        android.R.attr.selectableItemBackground, ripple, true
                    )
                    row.setBackgroundResource(ripple.resourceId)
                    return row
                }
            }
        }

        /** Secondary explanatory line inside a dialog custom view. */
        fun createHintText(context: Context, text: String): TextView {
            val density = context.resources.displayMetrics.density
            return TextView(context).apply {
                this.text = text
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                typeface = ResourcesCompat.getFont(context, R.font.inter_regular)
                setLineSpacing(0f, 1.3f)
                setPadding(0, (10 * density).toInt(), 0, (6 * density).toInt())
            }
        }
    }
}

/**
 * ScrollView for the dialog body whose height is capped at [maxHeightPx]
 * (set by [CustomDialog] from [DialogSizing]) so long content scrolls
 * inside the card instead of growing it past the display.
 */
class DialogScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ScrollView(context, attrs) {

    var maxHeightPx: Int = Int.MAX_VALUE

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // UNSPECIFIED carries size 0; capping to that would collapse the
        // body to zero height, so fall back to the cap alone there.
        val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            maxHeightPx
        } else {
            minOf(MeasureSpec.getSize(heightMeasureSpec), maxHeightPx)
        }
        val capped = MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, capped)
    }
}
