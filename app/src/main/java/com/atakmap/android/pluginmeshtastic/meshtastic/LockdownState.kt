package com.atakmap.android.pluginmeshtastic.meshtastic

/** What the operator asked the device to do with a passphrase. */
enum class LockdownAction {
    /** Authorize this connection on a device that already has lockdown on. */
    UNLOCK,

    /** Turn lockdown on: first-time passphrase on a device that has it off. */
    PROVISION,

    /** Turn lockdown off (AdminMessage.lockdown_auth.disable). */
    DISABLE,
}

/**
 * Lockdown authentication state for a lockdown-capable Meshtastic device.
 *
 * Driven by FromRadio.lockdown_status. The UI subscribes to a flow of these.
 */
sealed class LockdownState {
    /** No lockdown signal received (firmware without lockdown support, or not connected). */
    object None : LockdownState()

    /**
     * Firmware supports lockdown but it is not active on this device (never provisioned,
     * or disabled). The device behaves like stock firmware; no auth is required.
     */
    object Disabled : LockdownState()

    /** Lockdown enable in progress and the device wants a first passphrase. */
    object NeedsProvision : LockdownState()

    /**
     * Storage is locked or this connection hasn't authed yet.
     * [reason] is the firmware-supplied `lock_reason` string (machine-readable);
     * unknown reasons are still treated as Locked.
     */
    data class Locked(val reason: String) : LockdownState()

    /** A passphrase has been sent and the device has not answered yet. */
    data class Authenticating(val action: LockdownAction) : LockdownState()

    /**
     * Session authorized. [bootsRemaining] and [validUntilEpoch] mirror the firmware's
     * session token TTL (epoch=0 means no wall-clock expiry).
     */
    data class Unlocked(val bootsRemaining: Int, val validUntilEpoch: Long) : LockdownState()

    /** Passphrase (or request) rejected, no rate-limit - retry allowed immediately. */
    data class UnlockFailed(val action: LockdownAction) : LockdownState()

    /** Rate-limited - caller must wait [backoffSeconds] before retrying. */
    data class UnlockBackoff(val backoffSeconds: Int, val action: LockdownAction) : LockdownState()

    /**
     * Synthetic state - set when the coordinator's pending Lock Now flag is resolved
     * by the next inbound LOCKED status (or a connection drop). UI should disconnect.
     */
    object LockNowAcknowledged : LockdownState()
}
