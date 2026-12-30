package dev.aah.lab

/** A missing foreground host is not a platform rejection: nobody has even attempted a launch. */
internal fun StudioQueueStartup.startWithForeground(
    workReady: () -> Boolean,
    hostReady: () -> Boolean,
    launch: () -> Unit,
    onRejected: () -> Unit,
) {
    if (!requestService { workReady() && hostReady() }) return
    try {
        launch()
    } catch (_: RuntimeException) {
        clearRequest()
        onRejected()
    }
}
