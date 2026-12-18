package dev.aah.lab

/** Maps the one main provider to process-local progress; child, summary and vision requests do not own drafts. */
internal class StudioLiveModelProgress(
    private val timeline: StudioTaskTimeline,
    private val displayText: (String) -> String,
    private val showText: () -> Boolean,
) {
    private var pending: Pair<Long, Long>? = null

    @Synchronized
    fun accept(event: StudioVisibleTextEvent) {
        when (event) {
            is StudioVisibleTextEvent.Started -> if (timeline.beginRequest(event.requestId)) {
                pending?.let { (_, old) ->
                    // The draft was superseded. No provider receipt established cancellation.
                    timeline.finish(old, StudioTimelineState.UNCONFIRMED)
                }
                pending = event.requestId to timeline.begin("模型请求", StudioTimelineState.WAITING)
            }
            is StudioVisibleTextEvent.Text -> {
                val row = pending?.takeIf { it.first == event.requestId }?.second ?: return
                if (showText() && timeline.visibleText(event.requestId, displayText(event.text)))
                    timeline.start(row)
            }
            is StudioVisibleTextEvent.Finished -> {
                val row = pending?.takeIf { it.first == event.requestId }?.second ?: return
                pending = null
                timeline.finishRequest(event.requestId, event.accepted)
                timeline.finish(
                    row,
                    if (event.accepted) StudioTimelineState.PASSED else StudioTimelineState.UNCONFIRMED,
                    if (event.accepted) "收到完整模型响应" else "本次模型响应未完成",
                )
            }
        }
    }
}
