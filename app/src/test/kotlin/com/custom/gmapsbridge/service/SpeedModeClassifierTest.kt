package com.custom.gmapsbridge.service

import com.custom.gmapsbridge.parser.TravelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedModeClassifierTest {

    @Test
    fun `smoother rejects poor accuracy and single-fix GPS spikes`() {
        val smoother = SpeedSmoother()
        // Reject poor accuracy (> 65m)
        assertNull(smoother.addSample(rawSpeedMps = 15.0, accuracyMeters = 80f, nowMs = 1_000L))

        // Steady walking ~1.4 m/s (~3.1 mph)
        val s1 = smoother.addSample(1.4, 6f, 2_000L)!!
        val s2 = smoother.addSample(1.4, 6f, 4_000L)!!
        assertTrue(s1 in 1.2..1.6)
        assertTrue(s2 in 1.2..1.6)

        // Move up to ~2.0 m/s so spike rejection is active, then inject bogus 25 m/s spike
        smoother.addSample(2.0, 6f, 5_000L)
        smoother.addSample(2.0, 6f, 6_000L)
        val afterSpike = smoother.addSample(25.0, 8f, 7_000L)!!
        assertTrue("Expected spike to be damped, got $afterSpike", afterSpike < 3.0)

        // Fast zero-snap after two near-zero samples
        smoother.addSample(0.2, 5f, 9_000L)
        val stopped = smoother.addSample(0.1, 5f, 11_000L)!!
        assertEquals(0.0, stopped, 0.001)
    }

    @Test
    fun `requires sustained walking speed for 45s and does not misclassify parking lot creep`() {
        val classifier = SpeedModeClassifier()
        var t = 0L
        // 40 seconds of slow movement (e.g. creeping through a parking lot) -> stays UNKNOWN
        for (i in 0 until 20) {
            t += 2_000L
            val mode = classifier.recordSpeedMph(3.2, t)
            assertEquals("Should stay UNKNOWN before 45s (at ${t}ms)", TravelMode.UNKNOWN, mode)
        }
        // Continuing steady walk past 45s span -> confirms WALKING
        t += 2_000L
        classifier.recordSpeedMph(3.1, t)
        t += 2_000L
        classifier.recordSpeedMph(3.2, t)
        t += 2_000L
        classifier.recordSpeedMph(3.3, t)
        t += 2_000L
        val confirmed = classifier.recordSpeedMph(3.2, t)
        assertEquals(TravelMode.WALKING, confirmed)
    }

    @Test
    fun `confirms cycling after 35s of sustained 12 mph`() {
        val classifier = SpeedModeClassifier()
        var t = 0L
        for (i in 0 until 17) {
            t += 2_000L
            assertEquals(TravelMode.UNKNOWN, classifier.recordSpeedMph(12.0, t))
        }
        // Reaches >= 35s span
        t += 2_000L
        classifier.recordSpeedMph(12.5, t)
        t += 2_000L
        assertEquals(TravelMode.CYCLING, classifier.recordSpeedMph(11.8, t))
    }

    @Test
    fun `confirms driving after sustained speed and persists through red lights`() {
        val classifier = SpeedModeClassifier()
        var t = 0L
        // Brief 20 mph burst (14s) is not enough
        for (i in 0 until 7) {
            t += 2_000L
            assertEquals(TravelMode.UNKNOWN, classifier.recordSpeedMph(21.0, t))
        }

        // Sustained >= 20s of >= 18 mph confirms DRIVING
        for (i in 0 until 4) {
            t += 2_000L
            classifier.recordSpeedMph(22.0, t)
        }
        assertEquals(TravelMode.DRIVING, classifier.getCurrentMode())

        // Slowing down / stopping at red light does not downgrade DRIVING
        for (i in 0 until 15) {
            t += 2_000L
            assertEquals(TravelMode.DRIVING, classifier.recordSpeedMph(3.0, t))
        }

        // Reset clears back to UNKNOWN for next trip
        classifier.reset()
        assertEquals(TravelMode.UNKNOWN, classifier.getCurrentMode())
    }

    @Test
    fun `parses OSM road context and ignores sidewalks next to car roads`() {
        val parkPathJson = """{"elements":[{"tags":{"highway":"footway"}},{"tags":{"highway":"path"}}]}"""
        val parkCtx = OsmMaxSpeedParser.parseRoadContext(parkPathJson, useMetric = false)
        assertEquals(OsmRoadClass.PEDESTRIAN_ONLY, parkCtx.roadClass)
        assertNull(parkCtx.speedLimit)

        val sidewalkNextToStreetJson = """{"elements":[{"tags":{"highway":"footway"}},{"tags":{"highway":"residential","maxspeed":"25 mph"}}]}"""
        val streetCtx = OsmMaxSpeedParser.parseRoadContext(sidewalkNextToStreetJson, useMetric = false)
        assertEquals(OsmRoadClass.MIXED_OR_ROAD, streetCtx.roadClass)
        assertEquals(25, streetCtx.speedLimit)

        val bikeTrailJson = """{"elements":[{"tags":{"highway":"cycleway"}}]}"""
        assertEquals(OsmRoadClass.CYCLEWAY_ONLY, OsmMaxSpeedParser.parseRoadContext(bikeTrailJson, false).roadClass)

        val highwayJson = """{"elements":[{"tags":{"highway":"motorway","maxspeed":"60 mph"}}]}"""
        val hwyCtx = OsmMaxSpeedParser.parseRoadContext(highwayJson, false)
        assertEquals(OsmRoadClass.CAR_ONLY, hwyCtx.roadClass)
        assertEquals(60, hwyCtx.speedLimit)
    }

    @Test
    fun `requires 2 consecutive off-car OSM hits and resets streak near car roads`() {
        val classifier = SpeedModeClassifier()
        // 1st pedestrian hit is not enough
        assertEquals(TravelMode.UNKNOWN, classifier.recordOsmRoadClass(OsmRoadClass.PEDESTRIAN_ONLY, 3.0))
        // Passing a car road resets streak
        assertEquals(TravelMode.UNKNOWN, classifier.recordOsmRoadClass(OsmRoadClass.MIXED_OR_ROAD, 3.0))
        // Single hit again still UNKNOWN
        assertEquals(TravelMode.UNKNOWN, classifier.recordOsmRoadClass(OsmRoadClass.PEDESTRIAN_ONLY, 3.0))
        // 2nd consecutive off-car pedestrian hit confirms WALKING
        assertEquals(TravelMode.WALKING, classifier.recordOsmRoadClass(OsmRoadClass.PEDESTRIAN_ONLY, 3.0))

        // Bike trail confirms CYCLING on 2nd consecutive hit
        classifier.reset()
        assertEquals(TravelMode.UNKNOWN, classifier.recordOsmRoadClass(OsmRoadClass.CYCLEWAY_ONLY, 11.0))
        assertEquals(TravelMode.CYCLING, classifier.recordOsmRoadClass(OsmRoadClass.CYCLEWAY_ONLY, 11.0))

        // Motorway confirms DRIVING on 2nd consecutive hit
        classifier.reset()
        assertEquals(TravelMode.UNKNOWN, classifier.recordOsmRoadClass(OsmRoadClass.CAR_ONLY, 45.0))
        assertEquals(TravelMode.DRIVING, classifier.recordOsmRoadClass(OsmRoadClass.CAR_ONLY, 45.0))
    }

    @Test
    fun `smoother ramps smoothly from 0 mph to city speed and rejects invalid speeds`() {
        val smoother = SpeedSmoother()
        assertNull(smoother.addSample(-1.0, 5f, 1_000L))
        assertNull(smoother.addSample(Double.NaN, 5f, 2_000L))
        assertNull(smoother.addSample(80.0, 5f, 3_000L)) // > 145 mph

        // Start stopped (0 m/s), then accelerate to 13.4 m/s (30 mph) — 2nd moving fix ramps up cleanly
        smoother.addSample(0.0, 6f, 4_000L)
        smoother.addSample(0.0, 6f, 5_000L)
        smoother.addSample(13.4, 6f, 6_000L)
        val ramped = smoother.addSample(13.4, 6f, 7_000L)!!
        assertTrue("Expected ramp-up from 0 to not stall, got $ramped", ramped > 4.0)
    }

    @Test
    fun `fast highway speed confirms driving in 10s and upgrades cycling to driving`() {
        val classifier = SpeedModeClassifier()
        var t = 0L
        // 10s of >= 28 mph confirms DRIVING quickly
        for (i in 0 until 6) {
            t += 2_000L
            classifier.recordSpeedMph(45.0, t)
        }
        assertEquals(TravelMode.DRIVING, classifier.getCurrentMode())

        // Cycling on multi-use pedestrian path at 10 mph classifies as CYCLING
        classifier.reset()
        classifier.recordOsmRoadClass(OsmRoadClass.PEDESTRIAN_ONLY, 10.0)
        assertEquals(TravelMode.CYCLING, classifier.recordOsmRoadClass(OsmRoadClass.PEDESTRIAN_ONLY, 10.0))

        // Accelerating to 32 mph for 10s upgrades CYCLING -> DRIVING
        t = 0L
        for (i in 0 until 6) {
            t += 2_000L
            classifier.recordSpeedMph(32.0, t)
        }
        assertEquals(TravelMode.DRIVING, classifier.getCurrentMode())
    }
}
