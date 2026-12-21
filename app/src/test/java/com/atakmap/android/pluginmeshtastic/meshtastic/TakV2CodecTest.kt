package com.atakmap.android.pluginmeshtastic.meshtastic

import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.meshtastic.tak.MeshEncodeResult
import org.meshtastic.tak.TakFragment

/** CoT fixtures are copies of TAKPacket-SDK's testdata/cot_xml. */
class TakV2CodecTest {

    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/cot/$name.xml")!!.bufferedReader().use { it.readText() }

    private fun attr(xml: String, name: String): String? =
        Regex("""\b$name="([^"]*)"""").find(xml)?.groupValues?.get(1)

    private fun roundTrip(name: String): String {
        val xml = fixture(name)
        val encoded = TakV2Codec().encode(xml)
        assertEquals(MeshEncodeResult.Outcome.SINGLE_FRAME, encoded.outcome)
        val frames = encoded.frames!!
        assertEquals(1, frames.size)
        assertTrue("frame is ${frames[0].size} bytes", frames[0].size <= TakFragment.DEFAULT_MAX_FRAME_BYTES)
        val decoded = TakV2Codec().decode(frames[0])
        assertNotNull(decoded)
        assertEquals(attr(xml, "uid"), attr(decoded!!, "uid"))
        assertEquals(attr(xml, "type"), attr(decoded, "type"))
        return decoded
    }

    @Test fun pliRoundTripsInOneFrame() {
        val decoded = roundTrip("pli_full")
        assertTrue(decoded.contains("<contact"))
    }

    @Test fun pairedSelfReportsKeepDifferentExpiryTimes() {
        val codec = TakV2Codec()
        val filter = SelfReportFilter(TestTimeSource())
        val pli = fixture("pli_full")
        fun frame(xml: String) = codec.encode(xml).frames!!.single()

        assertTrue(filter.shouldSend(frame(pli)))
        assertFalse(filter.shouldSend(frame(pli)))
        assertTrue(filter.shouldSend(frame(pli.replace("15:30:45Z", "15:35:45Z"))))
    }

    @Test fun geoChatRoundTripsInOneFrame() {
        val decoded = roundTrip("geochat_broadcast")
        assertTrue(decoded.contains("<remarks"))
    }

    @Test fun markerRoundTripsInOneFrame() {
        roundTrip("marker_spot")
    }

    @Test fun oversizeCotIsFragmentedAndReassembled() {
        // Long remarks push the event past one LoRa frame.
        val remarks = (1..120).joinToString(" ") { "word$it-${it * 7919 % 1000}" }
        val xml = fixture("marker_spot").replace("</detail>", "<remarks>$remarks</remarks></detail>")
        val sender = TakV2Codec()
        val encoded = sender.encode(xml)
        assertEquals(MeshEncodeResult.Outcome.FRAGMENTED, encoded.outcome)
        val frames = encoded.frames!!
        assertTrue(frames.size > 1)
        frames.forEach { assertTrue(it.size <= TakFragment.DEFAULT_MAX_FRAME_BYTES) }

        val receiver = TakV2Codec()
        var decoded: String? = null
        for (frame in frames) {
            val out = receiver.decode(frame)
            if (out != null) {
                assertNull("event delivered twice", decoded)
                decoded = out
            }
        }
        assertNotNull(decoded)
        assertEquals(attr(xml, "uid"), attr(decoded!!, "uid"))
        assertTrue(decoded.contains("word120"))
    }
}
