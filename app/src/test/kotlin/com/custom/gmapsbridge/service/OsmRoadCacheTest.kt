package com.custom.gmapsbridge.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OsmRoadCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `persists across instances and serves both mph and kmh from same cell`() {
        val file = File(tempFolder.root, "osm_road_cache.json")
        val t0 = 1_700_000_000_000L

        val writer = OsmRoadCache(file)
        writer.put(
            lat = 47.61745,
            lon = -122.19640,
            speedLimitMph = 35,
            speedLimitKmh = 55,
            roadClass = OsmRoadClass.MIXED_OR_ROAD,
            nowMs = t0
        )

        // Nearby coordinate (~10 m away) falls in the same ~55 m cell and loads from disk
        val reader = OsmRoadCache(file)
        val hit = reader.get(lat = 47.61748, lon = -122.19638, nowMs = t0 + 60_000L)
        assertNotNull(hit)
        assertEquals(35, hit!!.toRoadContext(useMetric = false).speedLimit)
        assertEquals(55, hit.toRoadContext(useMetric = true).speedLimit)
        assertEquals(OsmRoadClass.MIXED_OR_ROAD, hit.toRoadContext(useMetric = false).roadClass)
    }

    @Test
    fun `expires entries after 7 days`() {
        val file = File(tempFolder.root, "osm_road_cache_ttl.json")
        val t0 = 1_700_000_000_000L
        val cache = OsmRoadCache(file)

        cache.put(47.61745, -122.19640, 25, 40, OsmRoadClass.MIXED_OR_ROAD, nowMs = t0)

        // Still valid at 6 days 23 hours
        val justBeforeExpiry = t0 + OsmRoadCache.DEFAULT_TTL_MS - 3_600_000L
        assertNotNull(cache.get(47.61745, -122.19640, nowMs = justBeforeExpiry))

        // Expired after 7 days + 1s
        val afterExpiry = t0 + OsmRoadCache.DEFAULT_TTL_MS + 1_000L
        assertNull(cache.get(47.61745, -122.19640, nowMs = afterExpiry))
    }

    @Test
    fun `evicts oldest entries when exceeding maxEntries`() {
        val file = File(tempFolder.root, "osm_road_cache_cap.json")
        val cache = OsmRoadCache(file, maxEntries = 3)
        val t0 = 1_700_000_000_000L

        cache.put(47.600, -122.200, 25, 40, OsmRoadClass.MIXED_OR_ROAD, nowMs = t0 + 1)
        cache.put(47.605, -122.200, 30, 50, OsmRoadClass.MIXED_OR_ROAD, nowMs = t0 + 2)
        cache.put(47.610, -122.200, 35, 55, OsmRoadClass.MIXED_OR_ROAD, nowMs = t0 + 3)
        cache.put(47.615, -122.200, 45, 70, OsmRoadClass.CAR_ONLY, nowMs = t0 + 4)

        assertEquals(3, cache.size(t0 + 10))
        // Oldest entry (47.600) was evicted
        assertNull(cache.get(47.600, -122.200, nowMs = t0 + 10))
        assertNotNull(cache.get(47.615, -122.200, nowMs = t0 + 10))
    }
}
