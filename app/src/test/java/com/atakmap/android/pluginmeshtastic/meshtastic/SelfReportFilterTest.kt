package com.atakmap.android.pluginmeshtastic.meshtastic

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfReportFilterTest {
    private val clock = TestTimeSource()
    private val filter = SelfReportFilter(clock)

    @Test fun duplicateDoesNotExtendTheWindow() {
        assertTrue(filter.shouldSend(byteArrayOf(1)))
        clock += 6.milliseconds
        assertFalse(filter.shouldSend(byteArrayOf(1)))
        clock += 244.milliseconds
        assertTrue(filter.shouldSend(byteArrayOf(1)))
    }

    @Test fun changedReportPassesImmediately() {
        assertTrue(filter.shouldSend(byteArrayOf(1)))
        assertTrue(filter.shouldSend(byteArrayOf(2)))
        assertTrue(filter.shouldSend(byteArrayOf(1)))
    }

    @Test fun newConnectionCanSendTheSameReport() {
        assertTrue(filter.shouldSend(byteArrayOf(1)))
        filter.reset()
        assertTrue(filter.shouldSend(byteArrayOf(1)))
    }
}
