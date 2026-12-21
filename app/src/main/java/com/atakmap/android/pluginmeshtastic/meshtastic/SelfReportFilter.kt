package com.atakmap.android.pluginmeshtastic.meshtastic

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** ATAK can dispatch the same self report for both network and server delivery. */
internal class SelfReportFilter(private val clock: TimeSource = TimeSource.Monotonic) {
    private var lastFrame: ByteArray? = null
    private var lastSend = clock.markNow()

    @Synchronized
    fun shouldSend(frame: ByteArray): Boolean {
        if (lastSend.elapsedNow() < 250.milliseconds && frame.contentEquals(lastFrame)) return false

        lastFrame = frame
        lastSend = clock.markNow()
        return true
    }

    @Synchronized
    fun reset() {
        lastFrame = null
    }
}
