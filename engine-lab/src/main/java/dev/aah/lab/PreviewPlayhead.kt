package dev.aah.lab

/** Ephemeral state for one open preview. MediaPlayer seek completions have no request ID. */
internal class PreviewPlayhead {
    var bookmark = 0
        private set
    private var inFlight: Int? = null
    private var latest: Int? = null
    val seeking get() = inFlight != null

    /** Serialize platform requests so an old completion cannot overwrite a newer drag. */
    fun request(target: Int): Int? {
        latest = target
        if (seeking) return null
        inFlight = target
        return target
    }

    fun onSeekComplete(): Int? {
        val finished = inFlight ?: return null
        val wanted = latest
        inFlight = null
        latest = null
        return if (wanted != null && wanted != finished) request(wanted) else null
    }

    fun suspendAt(knownPosition: Int?) {
        // A second background event during re-preparation has no position to replace the bookmark.
        bookmark = latest ?: knownPosition ?: bookmark
        inFlight = null
        latest = null
    }

    fun reset() {
        inFlight = null
        latest = null
        bookmark = 0
    }
}
