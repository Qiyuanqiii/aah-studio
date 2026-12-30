package dev.aah.lab

import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.TypedValue
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.textclassifier.TextClassifier
import android.widget.TextView
import android.widget.Toast
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.viewinterop.AndroidView

/** All spans currently emitted by replyStyles. The selected offsets index this *displayed* text. */
private fun AnnotatedString.androidProse(): CharSequence =
    if (spanStyles.isEmpty()) text else SpannableString(text).also { result ->
        for ((style, start, end) in spanStyles) {
            fun span(value: Any) = result.setSpan(value, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (style.fontWeight == FontWeight.Bold) span(StyleSpan(Typeface.BOLD))
            if (style.fontFamily == FontFamily.Monospace) span(TypefaceSpan("monospace"))
            if (style.color != Color.Unspecified) span(ForegroundColorSpan(style.color.toArgb()))
            if (style.background != Color.Unspecified) span(BackgroundColorSpan(style.background.toArgb()))
        }
    }

/**
 * The TextView selection callback exposes the framework's standard public menu IDs.
 * Only relabel those existing items; the Editor still owns their visibility, ordering,
 * action IDs, selection changes, copy operation and sharesheet dispatch.
 */
private data class NativeSelectionLabels(val copy: String, val share: String, val selectAll: String) {
    fun applyTo(menu: Menu): Boolean {
        var changed = false
        fun relabel(id: Int, label: String) {
            val item = menu.findItem(id) ?: return
            if (item.title != label) { item.setTitle(label); changed = true }
            if (item.titleCondensed != label) { item.setTitleCondensed(label); changed = true }
            // Preserve the presence of optional native accessibility hints, but not host-locale captions.
            if (item.contentDescription != null && item.contentDescription != label) {
                item.setContentDescription(label)
                changed = true
            }
            if (item.tooltipText != null && item.tooltipText != label) {
                item.setTooltipText(label)
                changed = true
            }
        }
        relabel(android.R.id.copy, copy)
        relabel(android.R.id.shareText, share)
        relabel(android.R.id.selectAll, selectAll)
        return changed
    }
}

@Composable
internal fun StudioSelectableMessageText(
    body: AnnotatedString, style: TextStyle, modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE, onClipped: ((Boolean) -> Unit)? = null,
    onClippedSelection: (() -> Unit)? = null,
    onSelection: ((String) -> Unit)?,
) {
    val displayed = remember(body) { body.androidProse() }
    val density = LocalDensity.current
    val font = LocalFontFamilyResolver.current.resolve(style.fontFamily, style.fontWeight ?: FontWeight.Normal).value as? Typeface
    val sizePx = with(density) { style.fontSize.toPx() }
    val linePx = with(density) { style.lineHeight.roundToPx() }
    val spacing = when {
        style.letterSpacing.isSp -> with(density) { style.letterSpacing.toPx() } / sizePx
        style.letterSpacing.isEm -> style.letterSpacing.value
        else -> 0f
    }
    val ink = LocalContentColor.current.toArgb()
    val nativeLabels = NativeSelectionLabels(
        copy = stringResource(R.string.studio_message_selection_copy),
        share = stringResource(R.string.studio_message_share),
        selectAll = stringResource(R.string.studio_message_selection_select_all),
    )
    val quoteLabel = stringResource(R.string.studio_message_quote_selection)
    val limitLabel = stringResource(R.string.studio_message_selection_limit, QUOTE_LIMIT)
    val clippedLabel = stringResource(R.string.studio_message_selection_clipped_hint)
    AndroidView(factory = ::MessageSelectionView, modifier = modifier, update = { view ->
        view.nativeLabels = nativeLabels
        view.quoteLabel = quoteLabel
        view.limitLabel = limitLabel
        view.clippedLabel = clippedLabel
        view.onClippedSelection = onClippedSelection
        view.quote = onSelection
        view.clipping = onClipped
        if (view.typeface != font) view.typeface = font
        if (view.textSize != sizePx) view.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
        if (view.lineHeight != linePx) view.lineHeight = linePx
        if (view.letterSpacing != spacing) view.letterSpacing = spacing
        if (view.currentTextColor != ink) view.setTextColor(ink)
        if (view.maxLines != maxLines) {
            view.maxLines = maxLines
            view.ellipsize = if (maxLines == Int.MAX_VALUE) null else TextUtils.TruncateAt.END
        }
        // No setText on a draft edit, bookmark change, or unrelated recomposition: it would drop both handles.
        if (view.rendered !== displayed) {
            view.rendered = displayed
            // Keep the selection-capable buffer even for plain String bodies.
            view.setText(displayed, TextView.BufferType.SPANNABLE)
        }
    })
}

private class MessageSelectionView(context: Context) : TextView(context) {
    var rendered: CharSequence? = null
    var clipping: ((Boolean) -> Unit)? = null
    private var mode: ActionMode? = null
    var nativeLabels: NativeSelectionLabels? = null
        set(value) {
            if (field == value) return
            field = value
            mode?.invalidate()
        }
    var quoteLabel: String = ""
        set(value) {
            if (field == value) return
            field = value
            mode?.invalidate()
        }
    var limitLabel: String = ""
    var clippedLabel: String = ""
    var onClippedSelection: (() -> Unit)? = null
    var quote: ((String) -> Unit)? = null
        set(value) {
            val change = (field == null) != (value == null)
            field = value
            if (change) mode?.invalidate()
        }

    init {
        setTextIsSelectable(true)
        setPadding(0, 0, 0, 0)
        includeFontPadding = false
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        // The platform getter and setter have different Kotlin nullability contracts.
        setTextClassifier(TextClassifier.NO_OP)
        customSelectionActionModeCallback = object : ActionMode.Callback {
            private fun update(menu: Menu): Boolean {
                val nativeChanged = nativeLabels?.applyTo(menu) == true
                val id = R.id.studio_quote_selected_text
                val item = menu.findItem(id)
                if (quote == null) {
                    if (item == null) return nativeChanged
                    menu.removeItem(id)
                    return true
                }
                if (item == null) {
                    menu.add(Menu.NONE, id, 1, quoteLabel).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    return true
                }
                if (item.title == quoteLabel) return nativeChanged
                item.title = quoteLabel
                return true
            }
            override fun onCreateActionMode(action: ActionMode, menu: Menu): Boolean {
                mode = action
                update(menu)
                return true
            }
            override fun onPrepareActionMode(action: ActionMode, menu: Menu): Boolean = update(menu)
            override fun onActionItemClicked(action: ActionMode, item: MenuItem): Boolean =
                item.itemId == R.id.studio_quote_selected_text && applySelection()
            override fun onDestroyActionMode(action: ActionMode) { if (action === mode) mode = null }
        }
    }

    private val fixedPreview get() = maxLines in 1 until Int.MAX_VALUE

    // TextView may bring the end of Select all into its own internal scroll viewport.
    // A collapsed chat bubble is a fixed preview, not a nested five-line text editor.
    // Keep that preview anchored while Android still owns the true selection/drag handles;
    // the unlimited full-message reader and the outer conversation scroll are unaffected.
    override fun scrollTo(x: Int, y: Int) {
        if (fixedPreview) super.scrollTo(0, 0) else super.scrollTo(x, y)
    }

    override fun computeScroll() {
        // TextView's animated scroller can write its offsets without calling scrollTo.
        if (!fixedPreview) super.computeScroll()
        else if (scrollX != 0 || scrollY != 0) super.scrollTo(0, 0)
    }

    private fun visibleEnd(): Int {
        val l = layout ?: return text.length
        val line = minOf(l.lineCount, maxLines) - 1
        if (line < 0) return 0
        return if (l.getEllipsisCount(line) > 0) l.getLineStart(line) + l.getEllipsisStart(line)
            else if (l.lineCount > maxLines) l.getLineEnd(line) else text.length
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (fixedPreview && (scrollX != 0 || scrollY != 0)) super.scrollTo(0, 0)
        clipping?.invoke(visibleEnd() < text.length)
    }

    private fun applySelection(): Boolean {
        val submit = quote ?: return false
        val start = minOf(selectionStart, selectionEnd)
        val end = maxOf(selectionStart, selectionEnd)
        if (start < 0 || end > text.length || end <= start) return false
        // Native Select all addresses the full backing buffer even when the bubble has only
        // five visible lines. Reject that range before touching the draft for both menu paths.
        if (end > visibleEnd() || (fixedPreview && (layout == null || scrollX != 0 || scrollY != 0))) {
            mode?.finish()
            onClippedSelection?.invoke() ?: Toast.makeText(context, clippedLabel, Toast.LENGTH_LONG).show()
            return true
        }
        if (end - start > QUOTE_LIMIT) {
            Toast.makeText(context, limitLabel, Toast.LENGTH_SHORT).show()
            return true
        }
        // Accessibility clients may supply offsets manually. Never persist half of a surrogate pair.
        if ((start > 0 && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) ||
            (end < text.length && text[end].isLowSurrogate() && text[end - 1].isHighSurrogate())) return false
        val fragment = text.subSequence(start, end).toString()
        if (fragment.isBlank()) return false
        mode?.finish()
        submit(fragment)
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (quote != null && selectionStart >= 0 && selectionEnd >= 0 && selectionStart != selectionEnd) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.studio_quote_selected_text,
                quoteLabel))
        }
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean =
        if (action == R.id.studio_quote_selected_text) applySelection() else super.performAccessibilityAction(action, args)
}
