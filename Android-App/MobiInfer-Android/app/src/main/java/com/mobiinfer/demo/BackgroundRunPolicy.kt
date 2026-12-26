package com.mobiinfer.demo

/**
 * Pure, JVM-testable policy for letting an in-flight chat turn or image draw
 * outlive its screen.
 *
 * Upstream stops the chat stream in `onStop()` on purpose ("the chat stream is
 * tied to this screen"). An agent has to keep working while other apps are in
 * front and with the screen off, so when the user leaves the setting on the run
 * continues and [BackgroundRunService] holds a foreground notification and a
 * wake lock for it instead. [MainActivity] applies the decisions.
 */
internal object BackgroundRunPolicy {

    /**
     * Whether work started in the Activity may keep running after `onStop()`.
     *
     * A run on the assistant's thread goes on while its bubble is up, whatever
     * the setting says: the bubble is there for exactly that, and its own
     * service keeps the process alive.
     */
    fun shouldKeepRunAlive(
        backgroundRunEnabled: Boolean,
        workActive: Boolean,
        assistantRun: Boolean = false,
    ): Boolean =
        workActive && (backgroundRunEnabled || assistantRun)

    /**
     * Whether the keep-alive foreground service should be up right now. It is
     * only needed while work is running with no Activity visible: while the
     * user is watching the chat there is nothing to keep alive and the
     * notification would only be noise.
     */
    fun shouldHoldService(
        backgroundRunEnabled: Boolean,
        workActive: Boolean,
        activityVisible: Boolean,
    ): Boolean = shouldKeepRunAlive(backgroundRunEnabled, workActive) && !activityVisible
}
