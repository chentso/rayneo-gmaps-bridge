package com.custom.gmapsbridge.service

import com.custom.gmapsbridge.parser.ManeuverType
import com.custom.gmapsbridge.parser.NavEvent
import com.custom.gmapsbridge.parser.NavIdlePayload
import com.custom.gmapsbridge.parser.NavStateDeduplicator
import com.custom.gmapsbridge.parser.NavUpdatePayload
import com.custom.gmapsbridge.parser.RawNotificationInput
import com.custom.gmapsbridge.parser.TravelMode
import com.custom.gmapsbridge.server.NavWebSocketServer
import com.custom.gmapsbridge.server.SpeedUnitMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BridgeRuntimeState(
    val serverRunning: Boolean = false,
    val serverError: String? = null,
    val endpointUrl: String = "ws://127.0.0.1:18765/nav",
    val tlsFingerprint: String? = null,
    val connectedClients: Int = 0,
    val connectedClientVersion: String? = null,
    val connectedClientProtocol: Int? = null,
    val gpsStatus: String = "Standby",
    val listenerConnected: Boolean = false,
    val latestRaw: RawNotificationInput? = null,
    val latestEvent: NavEvent = NavEvent.Idle(
        NavIdlePayload(timestampMs = System.currentTimeMillis(), reason = "idle")
    )
)

object BridgeStateHolder {
    private val _state = MutableStateFlow(BridgeRuntimeState())
    val state: StateFlow<BridgeRuntimeState> = _state.asStateFlow()

    private val deduplicator = NavStateDeduplicator()

    @Volatile
    private var serverRef: NavWebSocketServer? = null

    @Volatile
    private var liveSpeedValue: Int? = null

    @Volatile
    private var liveSpeedLimitValue: Int? = null

    @Volatile
    private var liveSpeedUnit: String = "mph"

    @Volatile
    private var prefSpeedUnitMode: SpeedUnitMode = SpeedUnitMode.AUTO

    @Volatile
    private var prefShowSpeedLimit: Boolean = false

    @Volatile
    private var prefSpeedLimitAlertEnabled: Boolean = true

    @Volatile
    private var prefSpeedLimitMargin: Int = 5

    @Volatile
    private var gpsDemandListener: ((Boolean) -> Unit)? = null

    @Volatile
    private var hudPrefsListener: ((SpeedUnitMode, Boolean, Int) -> Unit)? = null

    fun setGpsDemandListener(listener: ((Boolean) -> Unit)?) {
        gpsDemandListener = listener
        notifyGpsDemand()
    }

    fun setHudPreferencesListener(listener: ((SpeedUnitMode, Boolean, Int) -> Unit)?) {
        hudPrefsListener = listener
    }

    fun updateHudPreferences(
        unitMode: SpeedUnitMode,
        showSpeedLimit: Boolean,
        speedLimitAlertEnabled: Boolean = prefSpeedLimitAlertEnabled,
        speedLimitMargin: Int = prefSpeedLimitMargin
    ) {
        prefSpeedUnitMode = unitMode
        prefShowSpeedLimit = showSpeedLimit
        prefSpeedLimitAlertEnabled = speedLimitAlertEnabled
        prefSpeedLimitMargin = speedLimitMargin.coerceIn(0, 25)
        if (!showSpeedLimit) liveSpeedLimitValue = null
        hudPrefsListener?.invoke(unitMode, showSpeedLimit, prefSpeedLimitMargin)

        val current = _state.value.latestEvent
        if (current is NavEvent.Update) {
            val nextUnit = when (unitMode) {
                SpeedUnitMode.MPH -> "mph"
                SpeedUnitMode.KMH -> "km/h"
                SpeedUnitMode.AUTO -> liveSpeedUnit
            }
            val updated = current.payload.copy(
                timestampMs = System.currentTimeMillis(),
                speedLimitEnabled = showSpeedLimit,
                speedLimitAlertEnabled = speedLimitAlertEnabled,
                speedLimitMargin = prefSpeedLimitMargin,
                speedLimit = if (showSpeedLimit) current.payload.speedLimit ?: liveSpeedLimitValue else null,
                speedUnit = nextUnit
            )
            publishNavUpdate(updated, bypassDedup = true)
        }
    }

    private fun notifyGpsDemand() {
        val current = _state.value
        val activeMaps = current.latestEvent is NavEvent.Update &&
            current.latestEvent.payload.source == "google_maps" &&
            current.latestEvent.payload.travelMode != TravelMode.TRANSIT
        val needGps = current.serverRunning && current.connectedClients > 0 && activeMaps
        gpsDemandListener?.invoke(needGps)
    }

    fun attachServer(
        server: NavWebSocketServer,
        endpointUrl: String,
        tlsFingerprint: String?
    ) {
        serverRef = server
        val current = _state.value.latestEvent
        server.broadcast(current)
        _state.value = _state.value.copy(
            serverRunning = true,
            serverError = null,
            endpointUrl = endpointUrl,
            tlsFingerprint = tlsFingerprint,
            connectedClients = server.connectedClientCount
        )
    }

    fun detachServer(error: String? = null) {
        serverRef = null
        _state.value = _state.value.copy(
            serverRunning = false,
            serverError = error,
            connectedClients = 0,
            connectedClientVersion = null,
            connectedClientProtocol = null
        )
    }

    fun updateClientCount(count: Int) {
        _state.value = _state.value.copy(connectedClients = count)
        notifyGpsDemand()
    }

    fun updateClientMeta(clientVersion: String?, clientProtocol: Int?) {
        _state.value = _state.value.copy(
            connectedClientVersion = clientVersion,
            connectedClientProtocol = clientProtocol
        )
    }

    fun updateGpsStatus(status: String) {
        if (_state.value.gpsStatus != status) {
            _state.value = _state.value.copy(gpsStatus = status)
        }
    }

    fun setListenerConnected(connected: Boolean) {
        _state.value = _state.value.copy(listenerConnected = connected)
    }

    fun onRawNotificationCaptured(raw: RawNotificationInput) {
        _state.value = _state.value.copy(latestRaw = raw)
    }

    private val speedModeClassifier = SpeedModeClassifier()

    @Synchronized
    fun onLiveSpeedUpdated(
        currentSpeed: Int?,
        speedLimit: Int?,
        speedUnit: String = "mph",
        osmRoadClass: OsmRoadClass = OsmRoadClass.NONE
    ) {
        liveSpeedValue = currentSpeed
        liveSpeedLimitValue = if (prefShowSpeedLimit) speedLimit else null
        liveSpeedUnit = speedUnit
        val speedMph = if (currentSpeed != null) {
            if (speedUnit.lowercase().contains("km")) currentSpeed * 0.621371 else currentSpeed.toDouble()
        } else {
            null
        }
        var inferredMode = if (speedMph != null) {
            speedModeClassifier.recordSpeedMph(speedMph, System.currentTimeMillis())
        } else {
            speedModeClassifier.getCurrentMode()
        }
        if (osmRoadClass != OsmRoadClass.NONE) {
            inferredMode = speedModeClassifier.recordOsmRoadClass(osmRoadClass, speedMph)
        }
        val current = _state.value.latestEvent
        if (current is NavEvent.Update && current.payload.source == "google_maps") {
            val resolvedMode = if (current.payload.travelMode == TravelMode.UNKNOWN) {
                inferredMode
            } else {
                current.payload.travelMode
            }
            val updated = current.payload.copy(
                timestampMs = System.currentTimeMillis(),
                currentSpeed = currentSpeed,
                speedLimit = liveSpeedLimitValue,
                speedUnit = speedUnit,
                travelMode = resolvedMode,
                speedLimitEnabled = prefShowSpeedLimit,
                speedLimitAlertEnabled = prefSpeedLimitAlertEnabled,
                speedLimitMargin = prefSpeedLimitMargin
            )
            publishNavUpdate(updated, bypassDedup = false)
        }
    }

    fun publishNavUpdate(payload: NavUpdatePayload, bypassDedup: Boolean = false) {
        val resolvedMode = if (payload.source == "google_maps" && payload.travelMode == TravelMode.UNKNOWN) {
            synchronized(this) { speedModeClassifier.getCurrentMode() }
        } else {
            payload.travelMode
        }
        val enriched = when {
            resolvedMode == TravelMode.TRANSIT -> payload.copy(
                travelMode = resolvedMode,
                currentSpeed = null,
                speedLimit = null
            )
            payload.source == "google_maps" &&
                payload.currentSpeed == null && payload.speedLimit == null -> payload.copy(
                travelMode = resolvedMode,
                currentSpeed = liveSpeedValue,
                speedLimit = if (prefShowSpeedLimit) liveSpeedLimitValue else null,
                speedUnit = liveSpeedUnit,
                speedLimitEnabled = prefShowSpeedLimit,
                speedLimitAlertEnabled = prefSpeedLimitAlertEnabled,
                speedLimitMargin = prefSpeedLimitMargin
            )
            else -> payload.copy(travelMode = resolvedMode)
        }
        if (!bypassDedup && !deduplicator.shouldEmitUpdate(enriched)) {
            return
        }
        val event = NavEvent.Update(enriched)
        _state.value = _state.value.copy(latestEvent = event)
        serverRef?.broadcast(event)
        notifyGpsDemand()
    }

    fun publishNavIdle(reason: String = "notification_cleared", bypassDedup: Boolean = false) {
        synchronized(this) { speedModeClassifier.reset() }
        if (!bypassDedup && !deduplicator.shouldEmitIdle()) {
            return
        }
        val event = NavEvent.Idle(
            NavIdlePayload(
                timestampMs = System.currentTimeMillis(),
                reason = reason
            )
        )
        _state.value = _state.value.copy(latestEvent = event)
        serverRef?.broadcast(event)
        notifyGpsDemand()
    }

    fun simulateTurn(
        maneuver: ManeuverType,
        distanceToTurn: String,
        primaryText: String,
        secondaryText: String = "",
        eta: String = "11:42 PM",
        remainingTime: String = "14 min",
        remainingDistance: String = "6.2 mi",
        currentSpeed: Int? = null,
        speedLimit: Int? = null,
        speedUnit: String = "mph",
        travelMode: TravelMode = TravelMode.DRIVING
    ) {
        val effectiveUnit = when (prefSpeedUnitMode) {
            SpeedUnitMode.MPH -> "mph"
            SpeedUnitMode.KMH -> "km/h"
            SpeedUnitMode.AUTO -> speedUnit
        }
        val payload = NavUpdatePayload(
            timestampMs = System.currentTimeMillis(),
            active = true,
            maneuver = maneuver,
            distanceToTurn = distanceToTurn,
            primaryText = primaryText,
            secondaryText = secondaryText,
            eta = eta,
            remainingTime = remainingTime,
            remainingDistance = remainingDistance,
            source = "simulator",
            currentSpeed = currentSpeed,
            speedLimit = if (prefShowSpeedLimit) speedLimit else null,
            speedUnit = effectiveUnit,
            travelMode = travelMode,
            speedLimitEnabled = prefShowSpeedLimit,
            speedLimitAlertEnabled = prefSpeedLimitAlertEnabled,
            speedLimitMargin = prefSpeedLimitMargin
        )
        publishNavUpdate(payload, bypassDedup = true)
    }

    fun toggleSimulatedDim() {
        val current = _state.value.latestEvent
        if (current is NavEvent.Update) {
            val nextDim = !(current.payload.forceDim == true)
            val updated = current.payload.copy(
                timestampMs = System.currentTimeMillis(),
                forceDim = nextDim
            )
            publishNavUpdate(updated, bypassDedup = true)
        }
    }

    fun simulateIdle() {
        publishNavIdle(reason = "simulator_clear", bypassDedup = true)
    }
}
