package dev.aah.lab

/** Row bounds are physical pixels. ScrollState.value is measured from the logical start. */
internal fun studioSelectionScroll(
    current: Int, viewport: Int, maxScroll: Int, left: Int, right: Int, rtl: Boolean,
): Int {
    // Before the first measure ScrollState reports a zero viewport and an unknown maximum.
    if (viewport <= 0 || maxScroll == Int.MAX_VALUE || right <= left) return current
    val start = if (rtl) viewport + maxScroll - right else left
    val end = start + (right - left)
    // Reveal only the clipped edge. If the label is wider than the window, show its start.
    return current.coerceIn(minOf(start, end - viewport), start).coerceIn(0, maxScroll)
}
