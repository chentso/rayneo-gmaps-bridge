package com.custom.gmapsbridge.parser

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class ManeuverType {
    STRAIGHT,
    SLIGHT_LEFT,
    LEFT,
    SHARP_LEFT,
    SLIGHT_RIGHT,
    RIGHT,
    SHARP_RIGHT,
    U_TURN_LEFT,
    U_TURN_RIGHT,
    ROUNDABOUT,
    MERGE,
    EXIT_LEFT,
    EXIT_RIGHT,
    FERRY,
    TRANSIT_WALK,
    TRANSIT_BUS,
    TRANSIT_TRAIN,
    ARRIVE,
    UNKNOWN
}

@Serializable
enum class TravelMode {
    DRIVING,
    CYCLING,
    WALKING,
    TRANSIT,
    UNKNOWN
}

data class RawNotificationInput(
    val packageName: String,
    val title: String? = null,
    val text: String? = null,
    val subText: String? = null,
    val bigText: String? = null,
    val category: String? = null,
    val isOngoing: Boolean = true,
    val iconHint: ManeuverType? = null,
    val isCarMode: Boolean = false,
    val colorHex: String? = null,
    val channelId: String? = null,
    val smallIconInfo: String? = null,
    val trackerIconInfo: String? = null
)

@Serializable
data class NavUpdatePayload(
    val type: String = "nav_update",
    val timestampMs: Long,
    val active: Boolean = true,
    val maneuver: ManeuverType,
    val distanceToTurn: String,
    val primaryText: String,
    val secondaryText: String,
    val eta: String,
    val remainingTime: String,
    val remainingDistance: String,
    val source: String = "google_maps",
    val currentSpeed: Int? = null,
    val speedLimit: Int? = null,
    val speedUnit: String = "mph",
    val travelMode: TravelMode = TravelMode.DRIVING,
    val speedLimitEnabled: Boolean = false,
    val speedLimitAlertEnabled: Boolean = true,
    val speedLimitMargin: Int = 5,
    val forceDim: Boolean? = null
) {
    /**
     * Content signature excluding volatile timestampMs for deduplication.
     */
    fun contentKey(): String = listOf(
        active.toString(),
        maneuver.name,
        distanceToTurn,
        primaryText,
        secondaryText,
        eta,
        remainingTime,
        remainingDistance,
        source,
        currentSpeed?.toString().orEmpty(),
        speedLimit?.toString().orEmpty(),
        speedUnit,
        travelMode.name,
        speedLimitEnabled.toString(),
        speedLimitAlertEnabled.toString(),
        speedLimitMargin.toString(),
        forceDim?.toString().orEmpty()
    ).joinToString("|")
}

@Serializable
data class NavIdlePayload(
    val type: String = "nav_idle",
    val timestampMs: Long,
    val reason: String = "notification_cleared"
)

@Serializable
data class HelloAckPayload(
    val type: String = "hello_ack",
    val bridgeVersion: String,
    val protocolVersion: Int = PROTOCOL_VERSION,
    val minClientProtocol: Int = MIN_CLIENT_PROTOCOL,
    val timestampMs: Long
) {
    companion object {
        const val PROTOCOL_VERSION = 2
        const val MIN_CLIENT_PROTOCOL = 1
    }
}

@Serializable
data class PongPayload(
    val type: String = "pong",
    val timestampMs: Long
)

@Serializable
data class AuthErrorPayload(
    val type: String = "auth_error",
    val message: String
)

@Serializable
data class HealthPayload(
    val status: String = "ok",
    val clients: Int,
    val tls: Boolean,
    val port: Int,
    val timestampMs: Long
)

sealed interface NavEvent {
    fun toJson(): String

    data class Update(val payload: NavUpdatePayload) : NavEvent {
        override fun toJson(): String = NavJson.encodeToString(payload)
    }

    data class Idle(val payload: NavIdlePayload) : NavEvent {
        override fun toJson(): String = NavJson.encodeToString(payload)
    }
}

val NavJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}
