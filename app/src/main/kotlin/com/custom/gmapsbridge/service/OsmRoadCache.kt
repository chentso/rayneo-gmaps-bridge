package com.custom.gmapsbridge.service

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.roundToLong

@Serializable
data class OsmCachedCell(
    val key: String,
    val speedLimitMph: Int? = null,
    val speedLimitKmh: Int? = null,
    val roadClass: String = OsmRoadClass.NONE.name,
    val cachedAtMs: Long
) {
    fun toRoadContext(useMetric: Boolean): OsmRoadContext {
        val parsedClass = runCatching { OsmRoadClass.valueOf(roadClass) }
            .getOrDefault(OsmRoadClass.NONE)
        return OsmRoadContext(
            speedLimit = if (useMetric) speedLimitKmh else speedLimitMph,
            roadClass = parsedClass
        )
    }
}

/**
 * Persistent 7-day spatial cache for OpenStreetMap road context (`maxspeed` + `highway` class),
 * keyed by ~55 m grid cells (0.0005 deg) and bounded to [MAX_ENTRIES] most-recent cells.
 */
class OsmRoadCache(
    private val cacheFile: File,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private var loaded = false
    private val entries = LinkedHashMap<String, OsmCachedCell>()

    @Synchronized
    fun get(lat: Double, lon: Double, nowMs: Long = System.currentTimeMillis()): OsmCachedCell? {
        ensureLoaded(nowMs)
        val key = cellKey(lat, lon)
        val entry = entries[key] ?: return null
        if (nowMs - entry.cachedAtMs > ttlMs) {
            entries.remove(key)
            persistQuietly()
            return null
        }
        return entry
    }

    @Synchronized
    fun put(
        lat: Double,
        lon: Double,
        speedLimitMph: Int?,
        speedLimitKmh: Int?,
        roadClass: OsmRoadClass,
        nowMs: Long = System.currentTimeMillis()
    ) {
        ensureLoaded(nowMs)
        val key = cellKey(lat, lon)
        entries[key] = OsmCachedCell(
            key = key,
            speedLimitMph = speedLimitMph,
            speedLimitKmh = speedLimitKmh,
            roadClass = roadClass.name,
            cachedAtMs = nowMs
        )
        pruneIfNeeded(nowMs)
        persistQuietly()
    }

    @Synchronized
    fun size(nowMs: Long = System.currentTimeMillis()): Int {
        ensureLoaded(nowMs)
        return entries.size
    }

    private fun ensureLoaded(nowMs: Long) {
        if (loaded) return
        loaded = true
        if (!cacheFile.exists()) return
        runCatching {
            val raw = cacheFile.readText()
            if (raw.isBlank()) return
            val decoded = json.decodeFromString<List<OsmCachedCell>>(raw)
            for (cell in decoded) {
                if (nowMs - cell.cachedAtMs <= ttlMs) {
                    entries[cell.key] = cell
                }
            }
        }
    }

    private fun pruneIfNeeded(nowMs: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.cachedAtMs > ttlMs) {
                it.remove()
            }
        }
        if (entries.size > maxEntries) {
            val sortedByOldest = entries.values.sortedBy { it.cachedAtMs }
            val toRemove = entries.size - maxEntries
            for (i in 0 until toRemove) {
                entries.remove(sortedByOldest[i].key)
            }
        }
    }

    private fun persistQuietly() {
        runCatching {
            cacheFile.parentFile?.mkdirs()
            cacheFile.writeText(json.encodeToString(entries.values.toList()))
        }
    }

    companion object {
        const val CACHE_FILE_NAME = "osm_road_cache.json"
        const val DEFAULT_TTL_MS = 7L * 24L * 60L * 60L * 1000L // 7 days
        const val MAX_ENTRIES = 500
        private const val GRID_STEP_DEG = 0.0005 // ~55 m latitude

        fun cellKey(lat: Double, lon: Double): String {
            val latBucket = (lat / GRID_STEP_DEG).roundToLong()
            val lonBucket = (lon / GRID_STEP_DEG).roundToLong()
            return "${latBucket}_${lonBucket}"
        }
    }
}
