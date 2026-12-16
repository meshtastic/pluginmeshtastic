package com.atakmap.android.pluginmeshtastic.meshtastic

import android.content.Context
import android.util.Log
import com.geeksville.mesh.MeshProtos as GeneratedMeshProtos
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Hook used by [LockdownCoordinator] to emit AdminMessage.lockdown_auth packets without
 * dragging the entire [MeshtasticManager] into the unit-test surface.
 */
interface LockdownSender {
    /**
     * Send AdminMessage.lockdown_auth with a passphrase.
     * [disable] = true asks the device to turn lockdown off; the TTL fields are then ignored.
     */
    fun sendLockdownAuth(passphrase: String, boots: Int, hours: Int, sessionSeconds: Int, disable: Boolean)

    /** Send AdminMessage.lockdown_auth with lock_now=true, empty passphrase. */
    fun sendLockNow()

    /** BLE MAC (or USB path) of the currently-connected device, or null. */
    fun getDeviceAddress(): String?

    /**
     * This connection has just been authorized. Everything the device sent before was
     * redacted, so the config, metadata and node list must be fetched again.
     */
    fun onSessionAuthorized()
}

/**
 * Drives the lockdown handshake.
 *
 * Lockdown is a runtime toggle on capable firmware:
 *  - off: the device reports DISABLED on connect and behaves like stock firmware.
 *    Sending a passphrase provisions it and turns lockdown on.
 *  - on: the device reports LOCKED until this connection proves the passphrase. Until
 *    then it redacts config and drops everything except the passphrase itself.
 *    Sending the passphrase with disable=true turns lockdown off again.
 *
 * The coordinator auto-replays a cached passphrase on connect, prompts when there is
 * none or it fails, and synthesizes [LockdownState.LockNowAcknowledged] for the
 * firmware's Lock-Now reboot (which may race the disconnect).
 *
 * State is per connection: [onConnect] resets it (firmware requires re-auth on every
 * new connection even if storage is already unlocked).
 */
class LockdownCoordinator(
    context: Context,
    private val sender: LockdownSender,
) {
    private val passphraseStore = LockdownPassphraseStore(context)

    private val _state = MutableStateFlow<LockdownState>(LockdownState.None)
    val state: StateFlow<LockdownState> = _state

    private val _sessionAuthorized = MutableStateFlow(false)
    val sessionAuthorized: StateFlow<Boolean> = _sessionAuthorized

    /**
     * True while lockdown is active on the device and this connection is not authorized:
     * the firmware is redacting what it sends and dropping what we send.
     */
    @Volatile var isGated: Boolean = false
        private set

    /** Last state that reflects the device rather than an in-flight or failed request. */
    @Volatile private var stableState: LockdownState = LockdownState.None

    @Volatile private var wasAutoAttempt = false
    @Volatile private var pendingAction: LockdownAction = LockdownAction.UNLOCK
    @Volatile private var pendingPassphrase: String? = null
    @Volatile private var pendingBoots: Int = 0
    @Volatile private var pendingHours: Int = 0
    @Volatile private var pendingSessionSeconds: Int = 0

    /**
     * Set when the operator has requested Lock Now and we are waiting for the firmware's
     * acknowledging LOCKED status. The next inbound LOCKED resolves it as
     * [LockdownState.LockNowAcknowledged]; if the link drops first, [onDisconnect] also
     * resolves it.
     */
    @Volatile private var pendingLockNow = false

    fun onConnect() {
        _sessionAuthorized.value = false
        isGated = false
        clearPending()
        pendingLockNow = false
        setStable(LockdownState.None)
    }

    fun onDisconnect() {
        // If a Lock Now was in flight and the link dropped before the status arrived,
        // treat the disconnect itself as the ack so the UI moves on.
        val lockNowInFlight = pendingLockNow
        pendingLockNow = false
        _sessionAuthorized.value = false
        isGated = false
        clearPending()
        stableState = LockdownState.None
        _state.value = if (lockNowInFlight) LockdownState.LockNowAcknowledged else LockdownState.None
    }

    private fun clearPending() {
        wasAutoAttempt = false
        pendingPassphrase = null
        pendingAction = LockdownAction.UNLOCK
    }

    private fun setStable(state: LockdownState) {
        stableState = state
        _state.value = state
    }

    /**
     * Route an inbound typed LockdownStatus. Caller has already verified
     * `FromRadio.payload_variant == lockdown_status`.
     */
    fun handleLockdownStatus(status: GeneratedMeshProtos.LockdownStatus) {
        Log.i(TAG, "LockdownStatus: state=${status.state} reason='${status.lockReason}' " +
                "boots=${status.bootsRemaining} until=${status.validUntilEpoch} " +
                "backoff=${status.backoffSeconds}")
        when (status.state) {
            GeneratedMeshProtos.LockdownStatus.State.DISABLED -> handleDisabled()
            GeneratedMeshProtos.LockdownStatus.State.NEEDS_PROVISION -> {
                isGated = true
                _sessionAuthorized.value = false
                setStable(LockdownState.NeedsProvision)
            }
            GeneratedMeshProtos.LockdownStatus.State.LOCKED -> handleLocked(status.lockReason ?: "")
            GeneratedMeshProtos.LockdownStatus.State.UNLOCKED -> handleUnlocked(status)
            GeneratedMeshProtos.LockdownStatus.State.UNLOCK_FAILED -> handleUnlockFailed(status.backoffSeconds)
            GeneratedMeshProtos.LockdownStatus.State.STATE_UNSPECIFIED,
            GeneratedMeshProtos.LockdownStatus.State.UNRECOGNIZED -> {
                Log.w(TAG, "Ignoring LockdownStatus with unspecified/unknown state")
            }
        }
    }

    private fun handleDisabled() {
        // Lockdown-capable firmware with lockdown off: nothing to authenticate, and any
        // passphrase cached for this device no longer applies.
        isGated = false
        _sessionAuthorized.value = false
        clearPending()
        sender.getDeviceAddress()?.let { passphraseStore.clearPassphrase(it) }
        setStable(LockdownState.Disabled)
    }

    private fun handleLocked(reason: String) {
        val wasAuthorized = _sessionAuthorized.value
        isGated = true
        _sessionAuthorized.value = false

        // Firmware emits a LOCKED status as the Lock-Now ack right before reboot.
        if (pendingLockNow) {
            pendingLockNow = false
            stableState = LockdownState.Locked(reason)
            _state.value = LockdownState.LockNowAcknowledged
            return
        }

        // The device is about to hard-lock and reboot; a replay would be dropped.
        if (reason == REASON_SESSION_BUDGET_EXHAUSTED) {
            setStable(LockdownState.Locked(reason))
            return
        }

        val address = sender.getDeviceAddress()
        val stored = address?.let { passphraseStore.getPassphrase(it) }
        if (stored != null) {
            // A session that timed out mid-connection is the firmware enforcing the
            // operator's max_session_seconds. Replaying the passphrase silently would
            // defeat that cap, so ask instead.
            if (wasAuthorized && stored.sessionSeconds > 0) {
                Log.i(TAG, "Session expired (cap=${stored.sessionSeconds}s); asking operator to re-authenticate")
                setStable(LockdownState.Locked(reason))
                return
            }
            Log.i(TAG, "Auto-replaying cached passphrase for $address (reason=$reason)")
            stableState = LockdownState.Locked(reason)
            wasAutoAttempt = true
            pendingAction = LockdownAction.UNLOCK
            pendingPassphrase = stored.passphrase
            pendingBoots = stored.boots
            pendingHours = stored.hours
            pendingSessionSeconds = stored.sessionSeconds
            _state.value = LockdownState.Authenticating(LockdownAction.UNLOCK)
            sender.sendLockdownAuth(stored.passphrase, stored.boots, stored.hours, stored.sessionSeconds, disable = false)
            return
        }
        setStable(LockdownState.Locked(reason))
    }

    private fun handleUnlocked(status: GeneratedMeshProtos.LockdownStatus) {
        val address = sender.getDeviceAddress()
        val passphrase = pendingPassphrase
        if (address != null && passphrase != null && pendingAction != LockdownAction.DISABLE) {
            passphraseStore.savePassphrase(address, passphrase, pendingBoots, pendingHours, pendingSessionSeconds)
            Log.i(TAG, "Saved passphrase for $address")
        }
        clearPending()
        val wasAuthorized = _sessionAuthorized.value
        isGated = false
        _sessionAuthorized.value = true
        setStable(LockdownState.Unlocked(
            bootsRemaining = status.bootsRemaining,
            validUntilEpoch = status.validUntilEpoch.toLong() and 0xFFFFFFFFL,
        ))
        if (!wasAuthorized) sender.onSessionAuthorized()
    }

    private fun handleUnlockFailed(backoffSeconds: Int) {
        // Lock Now is refused on a connection that has not proven the passphrase.
        if (pendingLockNow) {
            pendingLockNow = false
            Log.w(TAG, "Lock Now refused: this connection is not authorized")
            _state.value = stableState
            return
        }
        val wasAuto = wasAutoAttempt
        val action = pendingAction
        clearPending()
        if (wasAuto) {
            if (backoffSeconds > 0) {
                Log.i(TAG, "Auto-unlock rate-limited (backoff=${backoffSeconds}s)")
                _state.value = LockdownState.UnlockBackoff(backoffSeconds, LockdownAction.UNLOCK)
            } else {
                // Assume the cached passphrase was changed on the device.
                sender.getDeviceAddress()?.let { passphraseStore.clearPassphrase(it) }
                Log.i(TAG, "Auto-unlock failed (wrong passphrase); cleared cached passphrase")
                setStable(LockdownState.Locked("auto_replay_wrong_passphrase"))
            }
            return
        }
        _state.value = if (backoffSeconds > 0) {
            LockdownState.UnlockBackoff(backoffSeconds, action)
        } else {
            LockdownState.UnlockFailed(action)
        }
    }

    /**
     * Operator-entered passphrase: unlocks a locked device, or turns lockdown on when the
     * device reports it off.
     *
     * @param sessionSeconds LockdownAuth.max_session_seconds; 0 = firmware default (no cap).
     * @return null when sent, otherwise a message explaining why the input was refused.
     */
    fun submitPassphrase(passphrase: String, boots: Int, hours: Int, sessionSeconds: Int): String? {
        validatePassphrase(passphrase)?.let { return it }
        if (boots !in 0..MAX_BOOTS) return "Boots must be between 0 and $MAX_BOOTS"
        if (hours < 0) return "Hours cannot be negative"
        if (sessionSeconds < 0) return "Session length cannot be negative"

        val action = if (stableState is LockdownState.Disabled) LockdownAction.PROVISION else LockdownAction.UNLOCK
        pendingAction = action
        pendingPassphrase = passphrase
        pendingBoots = boots
        pendingHours = hours
        pendingSessionSeconds = sessionSeconds
        wasAutoAttempt = false
        _state.value = LockdownState.Authenticating(action)
        sender.sendLockdownAuth(passphrase, boots, hours, sessionSeconds, disable = false)
        return null
    }

    /**
     * Turn lockdown off. The device verifies [passphrase], decrypts its storage back to
     * plaintext and reboots; the next connection reports DISABLED.
     *
     * @return null when sent, otherwise a message explaining why the input was refused.
     */
    fun disableLockdown(passphrase: String): String? {
        validatePassphrase(passphrase)?.let { return it }
        pendingAction = LockdownAction.DISABLE
        pendingPassphrase = null
        wasAutoAttempt = false
        _state.value = LockdownState.Authenticating(LockdownAction.DISABLE)
        sender.sendLockdownAuth(passphrase, 0, 0, 0, disable = true)
        return null
    }

    /** The operator dismissed a failure prompt: show what the device last reported. */
    fun dismissFailure() {
        val current = _state.value
        if (current is LockdownState.UnlockFailed || current is LockdownState.UnlockBackoff ||
            current is LockdownState.Authenticating) {
            _state.value = stableState
        }
    }

    /** User-initiated Lock Now. Only honoured by the device on an authorized connection. */
    fun lockNow() {
        if (!_sessionAuthorized.value) {
            Log.w(TAG, "Lock Now ignored: connection is not authorized")
            return
        }
        pendingLockNow = true
        sender.sendLockNow()
    }

    /** Drop any cached passphrase for the current device. */
    fun forgetCachedPassphrase(address: String? = sender.getDeviceAddress()) {
        address?.let { passphraseStore.clearPassphrase(it) }
    }

    companion object {
        private const val TAG = "LockdownCoordinator"

        /** LockdownAuth.passphrase is capped at 32 bytes on the wire. */
        const val MAX_PASSPHRASE_BYTES = 32

        /** The firmware stores the boot count in a uint8 and rejects anything larger. */
        const val MAX_BOOTS = 255

        const val REASON_SESSION_BUDGET_EXHAUSTED = "session_budget_exhausted"

        /** @return null when [passphrase] is acceptable, otherwise why it is not. */
        fun validatePassphrase(passphrase: String): String? {
            val bytes = passphrase.toByteArray(Charsets.UTF_8).size
            return when {
                bytes < 1 -> "Passphrase cannot be empty"
                bytes > MAX_PASSPHRASE_BYTES -> "Passphrase is $bytes bytes; the limit is $MAX_PASSPHRASE_BYTES"
                else -> null
            }
        }
    }
}
