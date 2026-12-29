package com.hermesandroid.relay.bridge

import com.hermesandroid.relay.network.relay.ConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Canonical Phone Connect link status reported to Jarvis and computer clients.
 */
@Serializable
enum class PhoneConnectStatus(val wireValue: String) {
    CONNECTED("connected"),
    RECONNECTING("reconnecting"),
    DISCONNECTED("disconnected"),
}

@Serializable
enum class PhoneConnectSurfaceStatus(val wireValue: String) {
    READY("ready"),
    PERMISSION_REQUIRED("permission_required"),
    PAUSED_LOCKED("paused_locked"),
    HALTED("halted"),
    UNAVAILABLE("unavailable"),
}

/**
 * Live readiness of all six WP4B Phone Connect control surfaces.
 */
@Serializable
data class PhoneConnectCapabilityMatrix(
    val notifications: PhoneConnectSurfaceStatus = PhoneConnectSurfaceStatus.UNAVAILABLE,
    val texts: PhoneConnectSurfaceStatus = PhoneConnectSurfaceStatus.UNAVAILABLE,
    val calls: PhoneConnectSurfaceStatus = PhoneConnectSurfaceStatus.UNAVAILABLE,
    val clipboard: PhoneConnectSurfaceStatus = PhoneConnectSurfaceStatus.UNAVAILABLE,
    val files: PhoneConnectSurfaceStatus = PhoneConnectSurfaceStatus.UNAVAILABLE,
    val screenDriving: PhoneConnectSurfaceStatus = PhoneConnectSurfaceStatus.UNAVAILABLE,
)

@Serializable
data class PhoneConnectSnapshot(
    val status: PhoneConnectStatus = PhoneConnectStatus.DISCONNECTED,
    val paired: Boolean = false,
    val pairedDeviceId: String? = null,
    val tailscaleConnected: Boolean = false,
    val tailscaleEndpoint: String? = null,
    val autoReconnectEnabled: Boolean = true,
    val reconnectAttempt: Int = 0,
    val lastConnectedAtMs: Long = 0L,
    val lastUpdatedMs: Long = 0L,
    val deviceLocked: Boolean = false,
    val haltedByUser: Boolean = false,
    val capabilities: PhoneConnectCapabilityMatrix = PhoneConnectCapabilityMatrix(),
) {
    fun toWireJson(): JsonObject = buildJsonObject {
        put("status", status.wireValue)
        put("paired", paired)
        pairedDeviceId?.let { put("paired_device_id", it) }
        put("tailscale_connected", tailscaleConnected)
        put("auto_reconnect", autoReconnectEnabled)
        put("reconnect_attempt", reconnectAttempt)
        put("device_locked", deviceLocked)
        put("halted_by_user", haltedByUser)
        put("last_connected_at_ms", lastConnectedAtMs)
        put("last_updated_ms", lastUpdatedMs)
        put("surfaces", buildJsonObject {
            put("notifications", capabilities.notifications.wireValue)
            put("texts", capabilities.texts.wireValue)
            put("calls", capabilities.calls.wireValue)
            put("clipboard", capabilities.clipboard.wireValue)
            put("files", capabilities.files.wireValue)
            put("screen_driving", capabilities.screenDriving.wireValue)
        })
    }
}

/**
 * Stateful Phone Connect coordinator for persistent Tailscale pairing,
 * automatic reconnection, and live surface readiness across notifications,
 * texts, calls, clipboard, files, and screen driving.
 */
class PhoneConnectStateMachine(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val _snapshot = MutableStateFlow(PhoneConnectSnapshot())
    val snapshot: StateFlow<PhoneConnectSnapshot> = _snapshot.asStateFlow()

    /**
     * Record one-time pairing completion. Once paired, subsequent network
     * drops transition through [PhoneConnectStatus.RECONNECTING] over Tailscale
     * without requiring the user to re-pair.
     */
    fun onPairingCompleted(
        deviceId: String,
        endpointUrl: String? = null,
        isTailscale: Boolean = isTailscaleEndpoint(endpointUrl),
    ): PhoneConnectSnapshot = synchronized(lock) {
        val now = clockMs()
        val next = _snapshot.value.copy(
            paired = true,
            pairedDeviceId = deviceId.trim().takeIf { it.isNotEmpty() },
            tailscaleConnected = isTailscale || _snapshot.value.tailscaleConnected,
            tailscaleEndpoint = if (isTailscale) endpointUrl else _snapshot.value.tailscaleEndpoint,
            lastUpdatedMs = now,
        )
        _snapshot.value = next
        next
    }

    fun onPairingCleared(): PhoneConnectSnapshot = synchronized(lock) {
        val now = clockMs()
        val next = PhoneConnectSnapshot(
            status = PhoneConnectStatus.DISCONNECTED,
            paired = false,
            pairedDeviceId = null,
            tailscaleConnected = _snapshot.value.tailscaleConnected,
            autoReconnectEnabled = _snapshot.value.autoReconnectEnabled,
            lastUpdatedMs = now,
        )
        _snapshot.value = next
        next
    }

    fun setAutoReconnectEnabled(enabled: Boolean): PhoneConnectSnapshot = synchronized(lock) {
        val next = _snapshot.value.copy(
            autoReconnectEnabled = enabled,
            lastUpdatedMs = clockMs(),
        )
        _snapshot.value = next
        next
    }

    /**
     * Map Relay transport [ConnectionState] and Tailscale health into the
     * canonical Phone Connect status (`connected` | `reconnecting` | `disconnected`).
     */
    fun onTransportStateChanged(
        connectionState: ConnectionState,
        tailscaleActive: Boolean,
        endpointUrl: String? = null,
        reconnectAttempt: Int = _snapshot.value.reconnectAttempt,
    ): PhoneConnectSnapshot = synchronized(lock) {
        val now = clockMs()
        val current = _snapshot.value
        val endpointIsTailscale = isTailscaleEndpoint(endpointUrl)
        val effectiveTailscale = tailscaleActive || endpointIsTailscale
        val mappedStatus = when (connectionState) {
            ConnectionState.Connected -> PhoneConnectStatus.CONNECTED
            ConnectionState.Connecting,
            ConnectionState.Reconnecting -> {
                if (current.paired) PhoneConnectStatus.RECONNECTING
                else PhoneConnectStatus.DISCONNECTED
            }
            ConnectionState.Disconnected -> {
                if (current.paired && current.autoReconnectEnabled && effectiveTailscale) {
                    PhoneConnectStatus.RECONNECTING
                } else {
                    PhoneConnectStatus.DISCONNECTED
                }
            }
        }
        val next = current.copy(
            status = mappedStatus,
            tailscaleConnected = effectiveTailscale,
            tailscaleEndpoint = if (endpointIsTailscale) endpointUrl else current.tailscaleEndpoint,
            reconnectAttempt = if (mappedStatus == PhoneConnectStatus.CONNECTED) 0 else reconnectAttempt.coerceAtLeast(0),
            lastConnectedAtMs = if (mappedStatus == PhoneConnectStatus.CONNECTED) now else current.lastConnectedAtMs,
            lastUpdatedMs = now,
        )
        _snapshot.value = next
        next
    }

    /**
     * Refresh live capability status for all six Phone Connect surfaces.
     */
    fun updateCapabilities(
        isSideload: Boolean,
        notificationListenerGranted: Boolean,
        smsPermissionGranted: Boolean,
        callPermissionGranted: Boolean,
        accessibilityConnected: Boolean,
        masterToggleEnabled: Boolean,
        deviceLocked: Boolean,
        haltedByUser: Boolean,
    ): PhoneConnectSnapshot = synchronized(lock) {
        val current = _snapshot.value
        val online = current.status == PhoneConnectStatus.CONNECTED
        val notificationsStatus = when {
            !online -> PhoneConnectSurfaceStatus.UNAVAILABLE
            notificationListenerGranted -> PhoneConnectSurfaceStatus.READY
            else -> PhoneConnectSurfaceStatus.PERMISSION_REQUIRED
        }
        val textsStatus = when {
            !isSideload || !online -> PhoneConnectSurfaceStatus.UNAVAILABLE
            haltedByUser -> PhoneConnectSurfaceStatus.HALTED
            smsPermissionGranted -> PhoneConnectSurfaceStatus.READY
            else -> PhoneConnectSurfaceStatus.PERMISSION_REQUIRED
        }
        val callsStatus = when {
            !isSideload || !online -> PhoneConnectSurfaceStatus.UNAVAILABLE
            haltedByUser -> PhoneConnectSurfaceStatus.HALTED
            callPermissionGranted -> PhoneConnectSurfaceStatus.READY
            else -> PhoneConnectSurfaceStatus.PERMISSION_REQUIRED
        }
        val clipboardStatus = when {
            !isSideload || !online -> PhoneConnectSurfaceStatus.UNAVAILABLE
            haltedByUser -> PhoneConnectSurfaceStatus.HALTED
            accessibilityConnected -> PhoneConnectSurfaceStatus.READY
            else -> PhoneConnectSurfaceStatus.PERMISSION_REQUIRED
        }
        val filesStatus = when {
            !isSideload || !online -> PhoneConnectSurfaceStatus.UNAVAILABLE
            haltedByUser -> PhoneConnectSurfaceStatus.HALTED
            else -> PhoneConnectSurfaceStatus.READY
        }
        val screenDrivingStatus = when {
            !isSideload || !online -> PhoneConnectSurfaceStatus.UNAVAILABLE
            haltedByUser -> PhoneConnectSurfaceStatus.HALTED
            deviceLocked -> PhoneConnectSurfaceStatus.PAUSED_LOCKED
            accessibilityConnected && masterToggleEnabled -> PhoneConnectSurfaceStatus.READY
            else -> PhoneConnectSurfaceStatus.PERMISSION_REQUIRED
        }
        val next = current.copy(
            deviceLocked = deviceLocked,
            haltedByUser = haltedByUser,
            lastUpdatedMs = clockMs(),
            capabilities = PhoneConnectCapabilityMatrix(
                notifications = notificationsStatus,
                texts = textsStatus,
                calls = callsStatus,
                clipboard = clipboardStatus,
                files = filesStatus,
                screenDriving = screenDrivingStatus,
            ),
        )
        _snapshot.value = next
        next
    }

    /** True when the companion should automatically reconnect over Tailscale. */
    fun shouldAutoReconnect(): Boolean {
        val s = _snapshot.value
        return s.paired &&
            s.autoReconnectEnabled &&
            s.status != PhoneConnectStatus.CONNECTED &&
            (s.tailscaleConnected || !s.tailscaleEndpoint.isNullOrBlank())
    }

    internal fun resetForTest() = synchronized(lock) {
        _snapshot.value = PhoneConnectSnapshot()
    }

    companion object {
        fun isTailscaleEndpoint(endpointUrl: String?): Boolean {
            val raw = endpointUrl?.trim().orEmpty()
            if (raw.isEmpty()) return false
            val host = runCatching { java.net.URI(raw).host }.getOrNull()?.lowercase() ?: return false
            if (host.endsWith(".ts.net")) return true
            val parts = host.split('.')
            if (parts.size != 4) return false
            val first = parts[0].toIntOrNull() ?: return false
            val second = parts[1].toIntOrNull() ?: return false
            return first == 100 && second in 64..127
        }
    }
}

object PhoneConnectRegistry {
    val stateMachine = PhoneConnectStateMachine()
    val snapshot: StateFlow<PhoneConnectSnapshot> get() = stateMachine.snapshot
}
