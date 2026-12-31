package com.custom.gmapsbridge.service

import com.custom.gmapsbridge.parser.ManeuverType
import com.custom.gmapsbridge.parser.NavEvent
import com.custom.gmapsbridge.parser.NavUpdatePayload
import com.custom.gmapsbridge.parser.TravelMode
import com.custom.gmapsbridge.server.SpeedUnitMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BridgeStateHolderTest {

    @Before
    fun setup() {
        BridgeStateHolder.setGpsDemandListener(null)
        BridgeStateHolder.setHudPreferencesListener(null)
        BridgeStateHolder.detachServer(null)
        BridgeStateHolder.publishNavIdle(reason = "test_reset", bypassDedup = true)
        BridgeStateHolder.updateHudPreferences(
            unitMode = SpeedUnitMode.AUTO,
            showSpeedLimit = false,
            speedLimitAlertEnabled = true,
            speedLimitMargin = 5
        )
    }

    @After
    fun tearDown() {
        BridgeStateHolder.setGpsDemandListener(null)
        BridgeStateHolder.setHudPreferencesListener(null)
        BridgeStateHolder.detachServer(null)
        BridgeStateHolder.publishNavIdle(reason = "test_cleanup", bypassDedup = true)
    }

    @Test
    fun `enriches google maps updates with live speed and strips speed on transit`() {
        BridgeStateHolder.updateHudPreferences(
            unitMode = SpeedUnitMode.MPH,
            showSpeedLimit = true,
            speedLimitAlertEnabled = true,
            speedLimitMargin = 3
        )
        BridgeStateHolder.onLiveSpeedUpdated(currentSpeed = 42, speedLimit = 35, speedUnit = "mph")

        val drivingPayload = NavUpdatePayload(
            timestampMs = 1000L,
            maneuver = ManeuverType.RIGHT,
            distanceToTurn = "0.2 mi",
            primaryText = "NE 8th St",
            secondaryText = "",
            eta = "11:42 PM",
            remainingTime = "12 min",
            remainingDistance = "4.0 mi",
            source = "google_maps",
            travelMode = TravelMode.DRIVING
        )
        BridgeStateHolder.publishNavUpdate(drivingPayload, bypassDedup = true)

        val update = BridgeStateHolder.state.value.latestEvent as NavEvent.Update
        assertEquals(42, update.payload.currentSpeed)
        assertEquals(35, update.payload.speedLimit)
        assertEquals("mph", update.payload.speedUnit)
        assertTrue(update.payload.speedLimitEnabled)
        assertEquals(3, update.payload.speedLimitMargin)

        // Transit leg must strip speed & speedLimit to null
        val transitPayload = drivingPayload.copy(
            timestampMs = 2000L,
            maneuver = ManeuverType.TRANSIT_BUS,
            travelMode = TravelMode.TRANSIT
        )
        BridgeStateHolder.publishNavUpdate(transitPayload, bypassDedup = true)
        val transitUpdate = BridgeStateHolder.state.value.latestEvent as NavEvent.Update
        assertNull(transitUpdate.payload.currentSpeed)
        assertNull(transitUpdate.payload.speedLimit)
    }

    @Test
    fun `toggleSimulatedDim flips forceDim and simulateIdle returns to idle`() {
        BridgeStateHolder.simulateTurn(
            maneuver = ManeuverType.LEFT,
            distanceToTurn = "300 ft",
            primaryText = "Pine St"
        )
        val initial = BridgeStateHolder.state.value.latestEvent as NavEvent.Update
        assertNull(initial.payload.forceDim)

        BridgeStateHolder.toggleSimulatedDim()
        assertEquals(true, (BridgeStateHolder.state.value.latestEvent as NavEvent.Update).payload.forceDim)

        BridgeStateHolder.toggleSimulatedDim()
        assertEquals(false, (BridgeStateHolder.state.value.latestEvent as NavEvent.Update).payload.forceDim)

        BridgeStateHolder.simulateIdle()
        assertTrue(BridgeStateHolder.state.value.latestEvent is NavEvent.Idle)
    }

    @Test
    fun `updateHudPreferences disables speedLimit immediately when toggled off`() {
        BridgeStateHolder.updateHudPreferences(
            unitMode = SpeedUnitMode.MPH,
            showSpeedLimit = true,
            speedLimitAlertEnabled = true,
            speedLimitMargin = 5
        )
        BridgeStateHolder.simulateTurn(
            maneuver = ManeuverType.STRAIGHT,
            distanceToTurn = "1.0 mi",
            primaryText = "I-405 N",
            currentSpeed = 62,
            speedLimit = 60
        )
        assertEquals(60, (BridgeStateHolder.state.value.latestEvent as NavEvent.Update).payload.speedLimit)

        BridgeStateHolder.updateHudPreferences(
            unitMode = SpeedUnitMode.KMH,
            showSpeedLimit = false,
            speedLimitAlertEnabled = false,
            speedLimitMargin = 8
        )
        val after = (BridgeStateHolder.state.value.latestEvent as NavEvent.Update).payload
        assertNull(after.speedLimit)
        assertFalse(after.speedLimitEnabled)
        assertFalse(after.speedLimitAlertEnabled)
        assertEquals(8, after.speedLimitMargin)
        assertEquals("km/h", after.speedUnit)
    }
}
