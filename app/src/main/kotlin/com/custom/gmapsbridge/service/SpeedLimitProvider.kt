package com.custom.gmapsbridge.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Looper
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.custom.gmapsbridge.server.SpeedUnitMode
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

data class OsmRoadContext(
    val speedLimit: Int?,
    val roadClass: OsmRoadClass
)

/**
 * Pure parser for OpenStreetMap Overpass `maxspeed` + `highway` responses and US region bounding checks.
 */
object OsmMaxSpeedParser {
    private val MAXSPEED_JSON_REGEX = Regex(""""maxspeed"\s*:\s*"([^"]+)"""")
    private val HIGHWAY_JSON_REGEX = Regex(""""highway"\s*:\s*"([^"]+)"""")
    private val NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)""")

    private val MOTORWAY_TYPES = setOf("motorway", "motorway_link", "trunk", "trunk_link")
    private val CAR_ROAD_TYPES = setOf(
        "motorway", "motorway_link", "trunk", "trunk_link",
        "primary", "primary_link", "secondary", "secondary_link",
        "tertiary", "tertiary_link", "unclassified", "residential",
        "living_street", "service", "road", "track"
    )
    private val PEDESTRIAN_TYPES = setOf("footway", "pedestrian", "steps", "path", "bridleway")

    fun parseRoadContext(json: String, useMetric: Boolean): OsmRoadContext {
        val speedLimit = parseOverpassJson(json, useMetric)
        val highways = HIGHWAY_JSON_REGEX.findAll(json)
            .map { it.groupValues[1].trim().lowercase() }
            .toSet()

        val hasCarRoad = highways.any { it in CAR_ROAD_TYPES }
        val hasMotorway = highways.any { it in MOTORWAY_TYPES }
        val hasCycleway = "cycleway" in highways
        val hasPedestrian = highways.any { it in PEDESTRIAN_TYPES }

        val roadClass = when {
            highways.isEmpty() -> OsmRoadClass.NONE
            hasMotorway && !hasCycleway && !hasPedestrian -> OsmRoadClass.CAR_ONLY
            hasCarRoad -> OsmRoadClass.MIXED_OR_ROAD
            hasCycleway -> OsmRoadClass.CYCLEWAY_ONLY
            hasPedestrian -> OsmRoadClass.PEDESTRIAN_ONLY
            else -> OsmRoadClass.NONE
        }
        return OsmRoadContext(speedLimit = speedLimit, roadClass = roadClass)
    }

    fun parseOverpassJsonToMph(json: String): Int? = parseOverpassJson(json, useMetric = false)

    fun parseOverpassJson(json: String, useMetric: Boolean): Int? {
        val matches = MAXSPEED_JSON_REGEX.findAll(json)
            .mapNotNull { parseTag(it.groupValues[1], useMetric) }
            .toList()
        if (matches.isEmpty()) return null
        return matches.maxOrNull()
    }

    fun parseTagToMph(rawTag: String?): Int? = parseTag(rawTag, useMetric = false)

    fun parseTag(rawTag: String?, useMetric: Boolean): Int? {
        val s = rawTag?.trim()?.lowercase() ?: return null
        if (s.isEmpty() || s == "none" || s == "signals" || s == "variable" || s == "walk") {
            return null
        }
        val num = NUMBER_REGEX.find(s)?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
        if (num <= 0.0 || num > 250.0) return null

        val isTagMph = s.contains("mph")
        return if (useMetric) {
            if (isTagMph) {
                (((num * 1.609344) / 5.0).roundToInt() * 5).coerceAtLeast(5)
            } else {
                num.roundToInt()
            }
        } else {
            if (isTagMph) {
                num.roundToInt()
            } else {
                (((num * 0.621371) / 5.0).roundToInt() * 5).coerceAtLeast(5)
            }
        }
    }

    /**
     * Returns true when coordinates fall within US bounding boxes (Contiguous US, Alaska, Hawaii, PR/USVI).
     */
    fun isLikelyUsCoordinates(lat: Double, lon: Double): Boolean {
        val contiguousUs = lat in 24.4..49.0 && lon in -125.0..-66.9
        val alaska = lat in 51.2..71.5 && lon in -179.9..-129.9
        val hawaii = lat in 18.9..22.3 && lon in -160.3..-154.8
        val puertoRico = lat in 17.6..18.6 && lon in -67.3..-64.5
        return contiguousUs || alaska || hawaii || puertoRico
    }
}

/**
 * Battery-optimized GPS speed & optional OSM speed-limit provider:
 * - Automatically uses `mph` in the US and `km/h` outside the US, or obeys manual user override.
 * - Only runs while navigation is active AND at least one `.rpk` client is connected.
 * - Skips Overpass network requests completely unless Show Speed Limits is enabled.
 */
class SpeedLimitProvider(
    private val context: Context,
    private val onSpeedUpdated: (currentSpeed: Int?, speedLimit: Int?, speedUnit: String, osmRoadClass: OsmRoadClass) -> Unit
) : LocationListener {

    private val locationManager = context.getSystemService(LocationManager::class.java)
    private val telephonyManager = context.getSystemService(TelephonyManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()
    private val speedSmoother = SpeedSmoother()
    private val osmCache = OsmRoadCache(File(context.applicationContext.filesDir, OsmRoadCache.CACHE_FILE_NAME))
    private var lastCacheCellKey: String? = null

    @Volatile
    private var running = false

    @Volatile
    private var speedUnitMode: SpeedUnitMode = SpeedUnitMode.AUTO

    @Volatile
    private var showSpeedLimit: Boolean = false

    @Volatile
    private var speedLimitMargin: Int = 5

    @Volatile
    private var lastEmittedSpeed: Int? = null

    @Volatile
    private var lastSpeedLimit: Int? = null

    @Volatile
    private var lastSpeedUnit: String = "mph"

    private var lastSpeedEmitTimeMs: Long = 0L
    private var lastQueryTimeMs: Long = 0L
    private var lastQueryLocation: Location? = null
    private var lastFixLocation: Location? = null
    private var lastFixTimeMs: Long = 0L

    fun updatePreferences(
        unitMode: SpeedUnitMode,
        showSpeedLimit: Boolean,
        speedLimitMargin: Int = 5
    ) {
        val unitModeChanged = this.speedUnitMode != unitMode
        val limitToggledOn = !this.showSpeedLimit && showSpeedLimit
        this.speedUnitMode = unitMode
        this.showSpeedLimit = showSpeedLimit
        this.speedLimitMargin = speedLimitMargin.coerceIn(0, 25)

        if (!showSpeedLimit) lastSpeedLimit = null
        if (unitModeChanged || limitToggledOn) {
            lastQueryTimeMs = 0L
            lastQueryLocation = null
        }

        val useMetric = resolveUseMetric(lastFixLocation)
        lastSpeedUnit = if (useMetric) "km/h" else "mph"
        if (running) {
            onSpeedUpdated(lastEmittedSpeed, if (showSpeedLimit) lastSpeedLimit else null, lastSpeedUnit, OsmRoadClass.NONE)
        }
    }

    private fun resolveUseMetric(location: Location?): Boolean {
        return when (speedUnitMode) {
            SpeedUnitMode.MPH -> false
            SpeedUnitMode.KMH -> true
            SpeedUnitMode.AUTO -> {
                val netCountry = runCatching { telephonyManager?.networkCountryIso?.trim()?.lowercase() }.getOrNull()
                if (!netCountry.isNullOrEmpty() && netCountry.length == 2) {
                    return netCountry != "us"
                }
                if (location != null) {
                    return !OsmMaxSpeedParser.isLikelyUsCoordinates(location.latitude, location.longitude)
                }
                !Locale.getDefault().country.equals("US", ignoreCase = true)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            BridgeStateHolder.updateGpsStatus("No location permission")
            return
        }

        val lm = locationManager ?: return
        val subscribed = runCatching {
            val useFused = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                lm.allProviders.contains(LocationManager.FUSED_PROVIDER)
            val useGps = hasFine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)

            var registered = false
            var activeProviderName = ""
            if (useFused && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val request = LocationRequest.Builder(1500L)
                    .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                    .setMinUpdateIntervalMillis(1000L)
                    .setMinUpdateDistanceMeters(0f)
                    .build()
                lm.requestLocationUpdates(
                    LocationManager.FUSED_PROVIDER,
                    request,
                    context.mainExecutor,
                    this
                )
                registered = true
                activeProviderName = "Fused High-Acc"
            } else if (useGps) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1500L,
                    0f,
                    this,
                    Looper.getMainLooper()
                )
                registered = true
                activeProviderName = "GPS"
            } else if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    2500L,
                    5f,
                    this,
                    Looper.getMainLooper()
                )
                registered = true
                activeProviderName = "Network"
            }

            if (registered) {
                running = true
                BridgeStateHolder.updateGpsStatus("$activeProviderName listening...")
                val recentFix = (if (useFused) lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER) else null)
                    ?: lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                if (recentFix != null && (System.currentTimeMillis() - recentFix.time) < 60_000L) {
                    onLocationChanged(recentFix)
                }
            } else {
                BridgeStateHolder.updateGpsStatus("Location provider off")
            }
            registered
        }.getOrElse { err ->
            BridgeStateHolder.updateGpsStatus("GPS error: ${err.message ?: "failed"}")
            false
        }
        if (!subscribed) {
            running = false
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { locationManager?.removeUpdates(this) }
        speedSmoother.reset()
        lastEmittedSpeed = null
        lastSpeedLimit = null
        lastSpeedEmitTimeMs = 0L
        lastFixLocation = null
        lastFixTimeMs = 0L
        lastCacheCellKey = null
        BridgeStateHolder.updateGpsStatus("Standby")
    }

    fun shutdown() {
        stop()
        executor.shutdownNow()
    }

    override fun onLocationChanged(location: Location) {
        if (!running) return
        val now = System.currentTimeMillis()
        val accuracy = if (location.hasAccuracy()) location.accuracy else null
        if (accuracy != null && accuracy > SpeedSmoother.MAX_ACCEPTABLE_ACCURACY_M) {
            return
        }

        val useMetric = resolveUseMetric(location)
        val unit = if (useMetric) "km/h" else "mph"
        val unitChanged = unit != lastSpeedUnit
        if (unitChanged) {
            lastSpeedUnit = unit
            lastSpeedLimit = null
        }

        val rawSpeedMps: Float? = when {
            location.hasSpeed() -> location.speed
            else -> estimateSpeedMpsFromPreviousFix(location, now)
        }
        val smoothedSpeedMps: Double? = if (rawSpeedMps != null) {
            speedSmoother.addSample(rawSpeedMps.toDouble(), accuracy, now)
        } else {
            null
        }
        val speedInUnit = if (smoothedSpeedMps != null) {
            val raw = (smoothedSpeedMps * if (useMetric) 3.6 else 2.236936).roundToInt()
            if (raw < 2) 0 else raw
        } else {
            lastEmittedSpeed
        }
        val speedMphForThresholds = if (smoothedSpeedMps != null) {
            (smoothedSpeedMps * 2.236936).roundToInt()
        } else {
            if (useMetric) ((lastEmittedSpeed ?: 0) * 0.621371).roundToInt() else (lastEmittedSpeed ?: 0)
        }

        lastFixLocation = Location(location)
        lastFixTimeMs = now

        val speedChanged = speedInUnit != null && shouldEmitSpeed(speedInUnit, now)
        val accLabel = if (accuracy != null) "±${accuracy.roundToInt()}m" else ""
        if (speedInUnit != null) {
            BridgeStateHolder.updateGpsStatus("$speedInUnit $unit $accLabel".trim())
        }
        if (speedChanged || unitChanged) {
            if (speedInUnit != null) {
                lastEmittedSpeed = speedInUnit
                lastSpeedEmitTimeMs = now
            }
            onSpeedUpdated(
                lastEmittedSpeed,
                if (showSpeedLimit) lastSpeedLimit else null,
                lastSpeedUnit,
                OsmRoadClass.NONE
            )
        }

        if (!showSpeedLimit) return

        val lat = location.latitude
        val lon = location.longitude
        val tightAccuracy = accuracy != null && accuracy <= TIGHT_ROAD_CLASS_ACCURACY_M
        val cellKey = OsmRoadCache.cellKey(lat, lon)

        // 1. Instant local 7-day cache check whenever entering a new ~55m cell (zero network traffic)
        if (cellKey != lastCacheCellKey) {
            val cached = osmCache.get(lat, lon, now)
            if (cached != null) {
                lastCacheCellKey = cellKey
                lastQueryLocation = Location(location)
                val ctx = cached.toRoadContext(useMetric)
                val limitChanged = ctx.speedLimit != null && ctx.speedLimit != lastSpeedLimit
                if (limitChanged) {
                    lastSpeedLimit = ctx.speedLimit
                }
                val reportedClass = if (tightAccuracy) ctx.roadClass else OsmRoadClass.NONE
                if (limitChanged || reportedClass != OsmRoadClass.NONE) {
                    onSpeedUpdated(lastEmittedSpeed, lastSpeedLimit, lastSpeedUnit, reportedClass)
                }
                return
            }
        }

        // 2. Cache miss -> query Overpass subject to movement & 30s cooldown
        val movingEnough = lastQueryLocation == null || speedMphForThresholds >= MIN_QUERY_SPEED_MPH
        val prevLoc = lastQueryLocation
        val movedEnough = prevLoc == null || location.distanceTo(prevLoc) >= MIN_QUERY_DISTANCE_M
        val cooledDown = (now - lastQueryTimeMs) >= MIN_QUERY_INTERVAL_MS

        if (movingEnough && movedEnough && cooledDown) {
            lastQueryTimeMs = now
            lastQueryLocation = Location(location)
            lastCacheCellKey = cellKey
            executor.execute {
                val rawBody = fetchOsmRoadBody(lat, lon) ?: return@execute
                val ctxMph = OsmMaxSpeedParser.parseRoadContext(rawBody, useMetric = false)
                val limitKmh = OsmMaxSpeedParser.parseOverpassJson(rawBody, useMetric = true)
                osmCache.put(
                    lat = lat,
                    lon = lon,
                    speedLimitMph = ctxMph.speedLimit,
                    speedLimitKmh = limitKmh,
                    roadClass = ctxMph.roadClass,
                    nowMs = System.currentTimeMillis()
                )
                val resolvedLimit = if (useMetric) limitKmh else ctxMph.speedLimit
                if (running && showSpeedLimit) {
                    val limitChanged = resolvedLimit != null && resolvedLimit != lastSpeedLimit
                    if (limitChanged) {
                        lastSpeedLimit = resolvedLimit
                    }
                    val reportedClass = if (tightAccuracy) ctxMph.roadClass else OsmRoadClass.NONE
                    if (limitChanged || reportedClass != OsmRoadClass.NONE) {
                        onSpeedUpdated(lastEmittedSpeed, lastSpeedLimit, lastSpeedUnit, reportedClass)
                    }
                }
            }
        }
    }

    private fun estimateSpeedMpsFromPreviousFix(current: Location, nowMs: Long): Float? {
        val prev = lastFixLocation ?: return null
        val dtSec = (nowMs - lastFixTimeMs) / 1000.0
        if (dtSec < 1.0 || dtSec > 15.0) return null
        if (current.hasAccuracy() && current.accuracy > 50f) return null
        val meters = prev.distanceTo(current).toDouble()
        val mps = meters / dtSec
        if (mps < 0.0 || mps > 70.0) return null
        return mps.toFloat()
    }

    private fun shouldEmitSpeed(nextSpeed: Int, nowMs: Long): Boolean {
        val prev = lastEmittedSpeed ?: return true
        if (nextSpeed == prev) {
            // While moving at a steady speed (e.g. cruise control or steady walk), still feed the
            // sustained travel-mode classifier every 2s; NavStateDeduplicator suppresses duplicate WS frames.
            return nextSpeed > 0 && (nowMs - lastSpeedEmitTimeMs) >= STEADY_SPEED_SAMPLE_INTERVAL_MS
        }
        val limit = lastSpeedLimit
        val crossedLimit = limit != null && ((prev >= limit + speedLimitMargin) != (nextSpeed >= limit + speedLimitMargin))
        if (crossedLimit) return true
        if (abs(nextSpeed - prev) >= SPEED_DELTA_THRESHOLD) return true
        return (nowMs - lastSpeedEmitTimeMs) >= SPEED_EMIT_MIN_INTERVAL_MS
    }

    private fun fetchOsmRoadBody(lat: Double, lon: Double): String? {
        return runCatching {
            val query = "[out:json][timeout:6];way(around:25,$lat,$lon)[\"highway\"];out tags;"
            val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
            val conn = (URL("https://overpass-api.de/api/interpreter?data=$encoded").openConnection() as HttpURLConnection)
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 6000
            conn.setRequestProperty("User-Agent", "RayNeoGMapsNavHUD/1.0")
            try {
                if (conn.responseCode != 200) return null
                conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    companion object {
        private const val MIN_QUERY_INTERVAL_MS = 30_000L
        private const val MIN_QUERY_DISTANCE_M = 60f
        private const val MIN_QUERY_SPEED_MPH = 2
        private const val TIGHT_ROAD_CLASS_ACCURACY_M = 12f
        private const val SPEED_DELTA_THRESHOLD = 2
        private const val SPEED_EMIT_MIN_INTERVAL_MS = 3_000L
        private const val STEADY_SPEED_SAMPLE_INTERVAL_MS = 2_000L
    }
}
