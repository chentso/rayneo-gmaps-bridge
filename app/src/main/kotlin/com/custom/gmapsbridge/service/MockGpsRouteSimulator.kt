package com.custom.gmapsbridge.service

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.custom.gmapsbridge.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

data class MockGpsState(
    val running: Boolean = false,
    val speedMph: Int = 30,
    val progressPercent: Int = 0,
    val statusText: String = "Idle • Real Bellevue WA test loop",
    val error: String? = null
)

/**
 * Debug-only Mock GPS Route Simulator that injects realistic 1 Hz GPS fixes (lat/lon/speed/bearing)
 * into [LocationManager.GPS_PROVIDER] so real Google Maps navigates along a preset loop without leaving your desk.
 *
 * Requires Developer Options -> "Select mock location app" -> GMaps Nav HUD (debug builds only).
 */
object MockGpsRouteSimulator {

    // Real street loop in downtown Bellevue, WA (Bellevue Way NE -> NE 8th St -> 112th Ave NE -> NE 12th St)
    private data class Waypoint(val lat: Double, val lon: Double)

    private val ROUTE = listOf(
        Waypoint(47.61630, -122.20165), // Start: Bellevue Way NE & NE 6th St
        Waypoint(47.61745, -122.20165), // North to NE 8th St
        Waypoint(47.61745, -122.19640), // East on NE 8th St (toward 108th Ave NE)
        Waypoint(47.61745, -122.19125), // East on NE 8th St to 112th Ave NE
        Waypoint(47.62095, -122.19125), // North on 112th Ave NE to NE 12th St
        Waypoint(47.62095, -122.19640), // West on NE 12th St
        Waypoint(47.62095, -122.20165), // West on NE 12th St to Bellevue Way NE
        Waypoint(47.61630, -122.20165)  // South on Bellevue Way NE back to start
    )

    const val DEST_LAT = 47.62095
    const val DEST_LON = -122.19125

    private val _state = MutableStateFlow(MockGpsState())
    val state: StateFlow<MockGpsState> = _state.asStateFlow()

    private val handler = Handler(Looper.getMainLooper())
    private var locationManager: LocationManager? = null
    private var segmentIndex = 0
    private var segmentDistanceM = 0.0
    private var totalTraveledM = 0.0
    private val totalRouteLengthM: Double by lazy {
        var sum = 0.0
        for (i in 0 until ROUTE.lastIndex) {
            sum += distanceMeters(ROUTE[i], ROUTE[i + 1])
        }
        sum.coerceAtLeast(1.0)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!_state.value.running) return
            stepAndEmit()
            handler.postDelayed(this, 1000L)
        }
    }

    fun setSpeedMph(speedMph: Int) {
        val clamped = speedMph.coerceIn(0, 90)
        _state.value = _state.value.copy(speedMph = clamped)
    }

    @SuppressLint("MissingPermission")
    fun start(context: Context): Boolean {
        if (!BuildConfig.DEBUG) return false
        if (_state.value.running) return true

        val lm = context.applicationContext.getSystemService(LocationManager::class.java)
        if (lm == null) {
            _state.value = _state.value.copy(error = "LocationManager unavailable")
            return false
        }

        val setupError = registerTestProvider(lm)
        if (setupError != null) {
            _state.value = _state.value.copy(running = false, error = setupError)
            return false
        }

        locationManager = lm
        segmentIndex = 0
        segmentDistanceM = 0.0
        totalTraveledM = 0.0
        _state.value = _state.value.copy(
            running = true,
            progressPercent = 0,
            error = null,
            statusText = "Simulating ${_state.value.speedMph} mph on Bellevue loop"
        )
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
        return true
    }

    fun stop() {
        handler.removeCallbacks(tickRunnable)
        val lm = locationManager
        locationManager = null
        if (lm != null) {
            runCatching { lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, false) }
            runCatching { lm.removeTestProvider(LocationManager.GPS_PROVIDER) }
        }
        _state.value = _state.value.copy(
            running = false,
            progressPercent = 0,
            statusText = "Idle • Real Bellevue WA test loop",
            error = null
        )
    }

    private fun registerTestProvider(lm: LocationManager): String? {
        return try {
            runCatching { lm.removeTestProvider(LocationManager.GPS_PROVIDER) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val props = ProviderProperties.Builder()
                    .setHasAltitudeSupport(true)
                    .setHasSpeedSupport(true)
                    .setHasBearingSupport(true)
                    .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                    .setAccuracy(ProviderProperties.ACCURACY_FINE)
                    .build()
                lm.addTestProvider(LocationManager.GPS_PROVIDER, props)
            } else {
                @Suppress("DEPRECATION")
                lm.addTestProvider(
                    LocationManager.GPS_PROVIDER,
                    false,
                    false,
                    false,
                    false,
                    true,
                    true,
                    true,
                    1,
                    1
                )
            }
            lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true)
            null
        } catch (se: SecurityException) {
            "Enable in Developer Options -> Select mock location app -> GMaps Nav HUD"
        } catch (e: Exception) {
            e.message ?: "Failed to start mock GPS provider"
        }
    }

    private fun stepAndEmit() {
        val lm = locationManager ?: return
        val speedMph = _state.value.speedMph
        val speedMps = speedMph * 0.44704

        // Advance along the loop by 1 second of travel
        var remainingStepM = speedMps
        while (remainingStepM > 0.0) {
            val a = ROUTE[segmentIndex]
            val b = ROUTE[segmentIndex + 1]
            val segLen = distanceMeters(a, b).coerceAtLeast(1.0)
            val leftInSeg = segLen - segmentDistanceM
            if (remainingStepM < leftInSeg) {
                segmentDistanceM += remainingStepM
                totalTraveledM += remainingStepM
                remainingStepM = 0.0
            } else {
                remainingStepM -= leftInSeg
                totalTraveledM += leftInSeg
                segmentIndex = (segmentIndex + 1) % (ROUTE.size - 1)
                segmentDistanceM = 0.0
                if (segmentIndex == 0) {
                    totalTraveledM = 0.0
                }
            }
        }

        val a = ROUTE[segmentIndex]
        val b = ROUTE[segmentIndex + 1]
        val segLen = distanceMeters(a, b).coerceAtLeast(1.0)
        val frac = (segmentDistanceM / segLen).coerceIn(0.0, 1.0)
        val lat = a.lat + (b.lat - a.lat) * frac
        val lon = a.lon + (b.lon - a.lon) * frac
        val bearing = bearingDegrees(a, b)

        val loc = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = lat
            longitude = lon
            altitude = 45.0
            accuracy = 3.5f
            speed = speedMps.toFloat()
            this.bearing = bearing
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }

        runCatching {
            lm.setTestProviderLocation(LocationManager.GPS_PROVIDER, loc)
        }.onFailure { err ->
            stop()
            _state.value = _state.value.copy(error = err.message ?: "Mock GPS stopped")
            return
        }

        val pct = ((totalTraveledM / totalRouteLengthM) * 100.0).toInt().coerceIn(0, 100)
        _state.value = _state.value.copy(
            progressPercent = pct,
            statusText = "Simulating $speedMph mph • $pct% around Bellevue loop"
        )
    }

    private fun distanceMeters(a: Waypoint, b: Waypoint): Double {
        val out = FloatArray(1)
        Location.distanceBetween(a.lat, a.lon, b.lat, b.lon, out)
        return out[0].toDouble()
    }

    private fun bearingDegrees(a: Waypoint, b: Waypoint): Float {
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
    }
}
