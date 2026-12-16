package com.atakmap.android.pluginmeshtastic.meshtastic

import android.util.Log
import com.geeksville.mesh.ConfigProtos.Config.LoRaConfig.ModemPreset
import org.meshtastic.tak.CotMeshSanitizer
import org.meshtastic.tak.CotXmlBuilder
import org.meshtastic.tak.FragmentPolicy
import org.meshtastic.tak.MeshEncodeResult
import org.meshtastic.tak.TakCompressor
import org.meshtastic.tak.TakFragment
import org.meshtastic.tak.TakFragmenter
import org.meshtastic.tak.TakMeshReceiver
import org.meshtastic.tak.TakReassembler

/**
 * CoT XML <-> ATAK_PLUGIN_V2 (port 78) wire payloads, via TAKPacket-SDK.
 *
 * Outbound: CoT XML is sanitized, parsed to TAKPacketV2, zstd-compressed and, when it
 * does not fit one LoRa frame, split into a fragment burst.
 * Inbound: single frames are decoded directly; fragments are reassembled first.
 *
 * The SDK's fragmenter and receiver are not thread-safe, so every entry point here is
 * synchronized.
 */
class TakV2Codec {

    private val compressor = TakCompressor()
    private val xmlBuilder = CotXmlBuilder()

    private var aead = false
    private var frameAirtimeMillis = DEFAULT_FRAME_AIRTIME_MILLIS
    private var fragmenter = newFragmenter()
    private var receiver = newReceiver()

    private fun newFragmenter() = TakFragmenter(
        // 225 is what the other Meshtastic clients cap a port-78 payload at; an AEAD
        // channel carries less than that, so take whichever is smaller.
        minOf(TakFragment.DEFAULT_MAX_FRAME_BYTES, TakFragment.maxFrameBytes(aead))
    )

    private fun newReceiver() = TakMeshReceiver(TakReassembler(frameAirtimeMillis), compressor)

    /**
     * Match the codec to the radio: [channelUsesAead] shrinks the frame size, and
     * [preset] sets how long the receiver waits for the rest of a fragment burst.
     */
    @Synchronized
    fun configure(channelUsesAead: Boolean, preset: ModemPreset?) {
        if (channelUsesAead != aead) {
            aead = channelUsesAead
            fragmenter = newFragmenter()
        }
        val airtime = frameAirtimeFor(preset)
        if (airtime != frameAirtimeMillis) {
            frameAirtimeMillis = airtime
            receiver = newReceiver()
        }
    }

    /**
     * Encode one CoT event for the mesh.
     *
     * @return the frames to send, in order, each as its own port-78 packet. The outcome
     *         says whether that is one frame, a fragment burst, or nothing because the
     *         event is too large.
     * @throws IllegalArgumentException if [cotXml] cannot be parsed.
     */
    @Synchronized
    fun encode(cotXml: String): MeshEncodeResult {
        val clean = CotMeshSanitizer.stripNonEssentialForMesh(CotMeshSanitizer.normalizeCotXml(cotXml))
        return compressor.compressForMesh(clean, fragmenter, FragmentPolicy.FRAGMENT_FIRST)
    }

    /**
     * Handle one inbound port-78 payload.
     *
     * @return CoT XML once a whole event is available; null when [payload] is a fragment
     *         of an event that is not complete yet, or could not be decoded.
     */
    @Synchronized
    fun decode(payload: ByteArray): String? {
        return try {
            val now = System.currentTimeMillis()
            receiver.evictExpired(now)
            val packet = receiver.onPayload(payload, now) ?: return null
            CotMeshSanitizer.normalizeCotXml(xmlBuilder.build(packet))
        } catch (e: Exception) {
            Log.w(TAG, "Dropping undecodable port-78 payload (${payload.size} bytes): ${e.message}")
            null
        }
    }

    companion object {
        private const val TAG = "TakV2Codec"

        /** LONG_FAST, the firmware default preset. */
        private const val DEFAULT_FRAME_AIRTIME_MILLIS = 4200L

        /**
         * Approximate airtime of one full-size frame per modem preset. Only used to size
         * the reassembly timeouts, so rough figures are enough.
         */
        private fun frameAirtimeFor(preset: ModemPreset?): Long = when (preset) {
            ModemPreset.SHORT_TURBO -> 200L
            ModemPreset.SHORT_FAST -> 400L
            ModemPreset.MEDIUM_TURBO -> 650L
            ModemPreset.SHORT_SLOW -> 700L
            ModemPreset.MEDIUM_FAST -> 1300L
            ModemPreset.LONG_TURBO -> 2100L
            ModemPreset.MEDIUM_SLOW -> 2300L
            ModemPreset.LONG_FAST -> 4200L
            ModemPreset.LONG_MODERATE -> 8500L
            ModemPreset.LONG_SLOW -> 15000L
            ModemPreset.VERY_LONG_SLOW -> 30000L
            else -> DEFAULT_FRAME_AIRTIME_MILLIS
        }
    }
}
