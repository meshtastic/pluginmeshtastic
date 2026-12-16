package com.atakmap.android.pluginmeshtastic.meshtastic

import android.content.ContextWrapper
import com.geeksville.mesh.MeshProtos.LockdownStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * State-machine tests. The sender reports no device address, so the encrypted
 * passphrase cache (which needs a real Android Keystore) is never touched.
 */
class LockdownCoordinatorTest {

    private class FakeSender : LockdownSender {
        data class Auth(val passphrase: String, val boots: Int, val hours: Int, val sessionSeconds: Int, val disable: Boolean)
        val auths = mutableListOf<Auth>()
        var lockNows = 0
        var authorizedCallbacks = 0
        override fun sendLockdownAuth(passphrase: String, boots: Int, hours: Int, sessionSeconds: Int, disable: Boolean) {
            auths += Auth(passphrase, boots, hours, sessionSeconds, disable)
        }
        override fun sendLockNow() { lockNows++ }
        override fun getDeviceAddress(): String? = null
        override fun onSessionAuthorized() { authorizedCallbacks++ }
    }

    private val sender = FakeSender()
    private val coordinator = LockdownCoordinator(ContextWrapper(null), sender).also { it.onConnect() }

    private fun status(state: LockdownStatus.State, reason: String = "", backoff: Int = 0, boots: Int = 0) =
        LockdownStatus.newBuilder().setState(state).setLockReason(reason)
            .setBackoffSeconds(backoff).setBootsRemaining(boots).build()

    @Test fun disabledDeviceIsNotGated() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.DISABLED))
        assertEquals(LockdownState.Disabled, coordinator.state.value)
        assertFalse(coordinator.isGated)
    }

    @Test fun enablingLockdownFromDisabledProvisionsAndAuthorizes() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.DISABLED))
        assertNull(coordinator.submitPassphrase("hunter2", 5, 0, 3600))
        assertEquals(LockdownState.Authenticating(LockdownAction.PROVISION), coordinator.state.value)
        assertEquals(FakeSender.Auth("hunter2", 5, 0, 3600, false), sender.auths.single())

        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCKED, boots = 5))
        assertEquals(LockdownState.Unlocked(5, 0), coordinator.state.value)
        assertTrue(coordinator.sessionAuthorized.value)
        assertFalse(coordinator.isGated)
        assertEquals(1, sender.authorizedCallbacks)
    }

    @Test fun lockedDeviceIsGatedUntilUnlocked() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED, "needs_auth"))
        assertEquals(LockdownState.Locked("needs_auth"), coordinator.state.value)
        assertTrue(coordinator.isGated)

        assertNull(coordinator.submitPassphrase("hunter2", 0, 0, 0))
        assertEquals(LockdownState.Authenticating(LockdownAction.UNLOCK), coordinator.state.value)
        assertTrue("still gated while waiting for the device", coordinator.isGated)

        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCKED))
        assertFalse(coordinator.isGated)
        assertEquals(1, sender.authorizedCallbacks)
    }

    @Test fun wrongPassphraseReportsFailureAndStaysGated() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED, "needs_auth"))
        coordinator.submitPassphrase("nope", 0, 0, 0)
        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCK_FAILED))
        assertEquals(LockdownState.UnlockFailed(LockdownAction.UNLOCK), coordinator.state.value)
        assertTrue(coordinator.isGated)

        coordinator.dismissFailure()
        assertEquals(LockdownState.Locked("needs_auth"), coordinator.state.value)
    }

    @Test fun backoffCarriesSecondsAndAction() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED, "needs_auth"))
        coordinator.submitPassphrase("nope", 0, 0, 0)
        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCK_FAILED, backoff = 30))
        assertEquals(LockdownState.UnlockBackoff(30, LockdownAction.UNLOCK), coordinator.state.value)
    }

    @Test fun disableSendsPassphraseWithDisableFlag() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED, "needs_auth"))
        coordinator.submitPassphrase("hunter2", 0, 0, 0)
        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCKED))

        assertNull(coordinator.disableLockdown("hunter2"))
        assertEquals(LockdownState.Authenticating(LockdownAction.DISABLE), coordinator.state.value)
        assertTrue(sender.auths.last().disable)

        // Wrong passphrase: back to what the device last reported once dismissed.
        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCK_FAILED))
        assertEquals(LockdownState.UnlockFailed(LockdownAction.DISABLE), coordinator.state.value)
        coordinator.dismissFailure()
        assertEquals(LockdownState.Unlocked(0, 0), coordinator.state.value)
    }

    @Test fun sessionExpiryRevokesAuthorization() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED, "needs_auth"))
        coordinator.submitPassphrase("hunter2", 0, 0, 60)
        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCKED))

        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED, "needs_auth"))
        assertTrue(coordinator.isGated)
        assertFalse(coordinator.sessionAuthorized.value)
        assertEquals(LockdownState.Locked("needs_auth"), coordinator.state.value)

        // Re-authenticating fetches the config again.
        coordinator.submitPassphrase("hunter2", 0, 0, 60)
        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCKED))
        assertEquals(2, sender.authorizedCallbacks)
    }

    @Test fun lockNowNeedsAnAuthorizedConnection() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED, "needs_auth"))
        coordinator.lockNow()
        assertEquals(0, sender.lockNows)

        coordinator.submitPassphrase("hunter2", 0, 0, 0)
        coordinator.handleLockdownStatus(status(LockdownStatus.State.UNLOCKED))
        coordinator.lockNow()
        assertEquals(1, sender.lockNows)
        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED))
        assertEquals(LockdownState.LockNowAcknowledged, coordinator.state.value)
        assertTrue(coordinator.isGated)
    }

    @Test fun inputIsValidatedBeforeAnythingIsSent() {
        coordinator.handleLockdownStatus(status(LockdownStatus.State.LOCKED, "needs_auth"))
        assertNotNull(coordinator.submitPassphrase("", 0, 0, 0))
        assertNotNull(coordinator.submitPassphrase("x".repeat(33), 0, 0, 0))
        // 11 characters but 33 UTF-8 bytes
        assertNotNull(coordinator.submitPassphrase("€".repeat(11), 0, 0, 0))
        assertNotNull(coordinator.submitPassphrase("ok", 256, 0, 0))
        assertNotNull(coordinator.disableLockdown(""))
        assertTrue(sender.auths.isEmpty())
        assertNull(coordinator.submitPassphrase("€".repeat(10), 255, 0, 0))
    }
}
