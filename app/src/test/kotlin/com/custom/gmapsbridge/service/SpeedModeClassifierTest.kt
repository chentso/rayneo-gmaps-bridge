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
        // Reject poor accuracy (> 35m)
        assertNull(smoother.addSample(rawSpeedMps = 15.0, accuracyMeters = 48f, nowMs = 1_000L))

        // Steady walking ~1.4 m/s (~3.1 mph)
        val s1 = smoother.addSample(1.4, 6f, 2_000L)!!
        val s2 = smoother.addSample(1.4, 6f, 4_000L)!!
        assertTrue(s1 in 1.2..1.6)
        assertTrue(s2 in 1.2..1.6)

        // Sudden bogus GPS spike to 25 m/s (~56 mph) is rejected by accel/median filter
        val afterSpike = smoother.addSample(25.0, 8f, 5_000L)!!
        assertTrue("Expected spike to be damped, got $afterSpike", afterSpike < 3.0)

        // Fast zero-snap after two near-zero samples
        smoother.addSample(0.2, 5f, 7_000L)
        val stopped = smoother.addSample(0.1, 5f, 9_000L)!!
        assertEquals(0.0, stopped, 0.001)
    }

    @Test
    fun `requires sustained walking speed for 20s and ignores brief GPS spike`() {
        val classifier = SpeedModeClassifier()
        var t = 0L
        // First 16 seconds of walking -> still UNKNOWN
        for (i in 0 until 8) {
            t += 2_000L
            val mode = classifier.recordSpeedMph(3.2, t)
            assertEquals("Should stay UNKNOWN before 20s (at ${t}ms)", TravelMode.UNKNOWN, mode)
        }
        // Single noisy spike to 22 mph shouldn't falsely lock DRIVING
        t += 2_000L
        assertEquals(TravelMode.UNKNOWN, classifier.recordSpeedMph(22.0, t))

        // Continue walking past 20s span -> confirms WALKING
        t += 2_000L
        classifier.recordSpeedMph(3.1, t)
        t += 2_000L
        val confirmed = classifier.recordSpeedMph(3.3, t)
        assertEquals(TravelMode.WALKING, confirmed)
    }

    @Test
    fun `confirms cycling after 15s of sustained 12 mph`() {
        val classifier = SpeedModeClassifier()
        var t = 0L
        for (i in 0 until 7) {
            t += 2_000L
            assertEquals(TravelMode.UNKNOWN, classifier.recordSpeedMph(12.0, t))
        }
        // Reaches >= 15s span
        t += 2_000L
        classifier.recordSpeedMph(12.5, t)
        t += 2_000L
        assertEquals(TravelMode.CYCLING, classifier.recordSpeedMph(11.8, t))
    }

    @Test
    fun `confirms driving after sustained speed and persists through red lights`() {
        val classifier = SpeedModeClassifier()
        var t = 0L
        // Brief 20 mph burst (4s) is not enough
        assertEquals(TravelMode.UNKNOWN, classifier.recordSpeedMph(20.0, 2_000L))
        assertEquals(TravelMode.UNKNOWN, classifier.recordSpeedMph(21.0, 4_000L))
        assertEquals(TravelMode.UNKNOWN, classifier.recordSpeedMph(22.0, 6_000L))

        // Sustained >= 10s of >= 18 mph confirms DRIVING
        assertEquals(TravelMode.UNKNOWN, classifier.recordSpeedMph(22.0, 10_000L))
        assertEquals(TravelMode.DRIVING, classifier.recordSpeedMph(23.0, 12_000L))

        // Slowing down / stopping at red light does not downgrade DRIVING
        t = 14_000L
        for (i in 0 until 12) {
            t += 2_000L
            assertEquals(TravelMode.DRIVING, classifier.recordSpeedMph(3.0, t))
        }

        // Reset clears back to UNKNOWN for next trip
        classifier.reset()
        assertEquals(TravelMode.UNKNOWN, classifier.getCurrentMode())
    }
}
