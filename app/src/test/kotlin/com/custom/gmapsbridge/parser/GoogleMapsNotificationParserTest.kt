package com.custom.gmapsbridge.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleMapsNotificationParserTest {

    private fun mapsNotif(
        title: String? = null,
        text: String? = null,
        subText: String? = null,
        bigText: String? = null,
        isOngoing: Boolean = true,
        category: String? = "navigation",
        iconHint: ManeuverType? = null
    ) = RawNotificationInput(
        packageName = GoogleMapsNotificationParser.GOOGLE_MAPS_PACKAGE,
        title = title,
        text = text,
        subText = subText,
        bigText = bigText,
        category = category,
        isOngoing = isOngoing,
        iconHint = iconHint
    )

    @Test
    fun `parses standard right turn with feet and full trip subtext`() {
        val result = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "350 ft · Turn right",
                text = "NE 8th St",
                bigText = "NE 8th St\nKeep right at the fork",
                subText = "14 min · 6.2 mi · 11:42 PM ETA"
            ),
            nowMs = 1766992200000L
        )

        assertNotNull(result)
        assertEquals(ManeuverType.RIGHT, result!!.maneuver)
        assertEquals("350 ft", result.distanceToTurn)
        assertEquals("NE 8th St", result.primaryText)
        assertEquals("Keep right at the fork", result.secondaryText)
        assertEquals("14 min", result.remainingTime)
        assertEquals("6.2 mi", result.remainingDistance)
        assertEquals("11:42 PM", result.eta)
        assertEquals("google_maps", result.source)
    }

    @Test
    fun `parses left turn across yards meters miles and kilometers`() {
        val cases = listOf(
            "200 yd · Turn left" to "200 yd",
            "150 m · Turn left" to "150 m",
            "0.4 mi · Turn left" to "0.4 mi",
            "1.2 km · Turn left" to "1.2 km"
        )
        for ((title, expectedDist) in cases) {
            val res = GoogleMapsNotificationParser.parse(
                mapsNotif(title = title, text = "Main St", subText = "5 min · 1.5 km · 9:10 AM")
            )
            assertNotNull("Failed for $title", res)
            assertEquals(ManeuverType.LEFT, res!!.maneuver)
            assertEquals(expectedDist, res.distanceToTurn)
            assertEquals("Main St", res.primaryText)
        }
    }

    @Test
    fun `parses highway exit left and right`() {
        val rightExit = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "0.5 mi · Take exit 13B on the right",
                text = "I-405 N toward Bellevue",
                subText = "22 min · 14.3 mi · 12:05 PM"
            )
        )
        assertNotNull(rightExit)
        assertEquals(ManeuverType.EXIT_RIGHT, rightExit!!.maneuver)
        assertEquals("0.5 mi", rightExit.distanceToTurn)

        val leftExit = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "800 ft · Take left exit",
                text = "WA-520 W",
                subText = "11 min · 5.1 mi · 11:55 AM"
            )
        )
        assertNotNull(leftExit)
        assertEquals(ManeuverType.EXIT_LEFT, leftExit!!.maneuver)
    }

    @Test
    fun `parses merge roundabout and u-turn maneuvers`() {
        val merge = GoogleMapsNotificationParser.parse(
            mapsNotif(title = "0.3 mi · Merge onto I-90 E", text = "I-90 E")
        )
        assertEquals(ManeuverType.MERGE, merge!!.maneuver)

        val roundabout = GoogleMapsNotificationParser.parse(
            mapsNotif(title = "400 ft · At the roundabout, take the 2nd exit", text = "Lakeview Dr")
        )
        assertEquals(ManeuverType.ROUNDABOUT, roundabout!!.maneuver)

        val uTurnLeft = GoogleMapsNotificationParser.parse(
            mapsNotif(title = "500 ft · Make a U-turn", text = "116th Ave NE")
        )
        assertEquals(ManeuverType.U_TURN_LEFT, uTurnLeft!!.maneuver)

        val uTurnRight = GoogleMapsNotificationParser.parse(
            mapsNotif(title = "500 ft · Make a right U-turn", text = "116th Ave NE")
        )
        assertEquals(ManeuverType.U_TURN_RIGHT, uTurnRight!!.maneuver)
    }

    @Test
    fun `parses slight and sharp turns plus ferry and arrival`() {
        assertEquals(ManeuverType.SLIGHT_LEFT, GoogleMapsNotificationParser.classifyManeuver("Keep left at the fork"))
        assertEquals(ManeuverType.SLIGHT_RIGHT, GoogleMapsNotificationParser.classifyManeuver("Slight right onto Mercer St"))
        assertEquals(ManeuverType.SHARP_LEFT, GoogleMapsNotificationParser.classifyManeuver("Sharp left onto 4th Ave"))
        assertEquals(ManeuverType.SHARP_RIGHT, GoogleMapsNotificationParser.classifyManeuver("Sharp right onto Pine St"))
        assertEquals(ManeuverType.FERRY, GoogleMapsNotificationParser.classifyManeuver("Board the Bainbridge Island ferry"))

        val arrive = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "50 ft",
                text = "Your destination is on the right",
                subText = "0 min · 50 ft · 11:42 PM"
            )
        )
        assertNotNull(arrive)
        assertEquals(ManeuverType.ARRIVE, arrive!!.maneuver)
        assertEquals("50 ft", arrive.distanceToTurn)
    }

    @Test
    fun `uses icon hint fallback when text has no maneuver keywords`() {
        val result = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "600 ft",
                text = "NE 12th St",
                iconHint = ManeuverType.LEFT
            )
        )
        assertNotNull(result)
        assertEquals(ManeuverType.LEFT, result!!.maneuver)
        assertEquals("600 ft", result.distanceToTurn)
        assertEquals("NE 12th St", result.primaryText)
    }

    @Test
    fun `parses transit bus and train legs with stop counts and transit mode`() {
        val bus = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "Board Bus 550 · 4 min",
                text = "Ride 4 stops toward Bellevue",
                subText = "18 min · 5.4 mi · 11:46 PM"
            )
        )
        assertNotNull(bus)
        assertEquals(ManeuverType.TRANSIT_BUS, bus!!.maneuver)
        assertEquals(TravelMode.TRANSIT, bus.travelMode)
        assertEquals("4 stops", bus.distanceToTurn)

        val train = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "Board 1 Line · 3 min",
                text = "Next stop: Capitol Hill Station",
                bigText = "Next stop: Capitol Hill Station\nGet off at Westlake Station",
                subText = "22 min · 7.8 mi · 11:50 PM"
            )
        )
        assertNotNull(train)
        assertEquals(ManeuverType.TRANSIT_TRAIN, train!!.maneuver)
        assertEquals(TravelMode.TRANSIT, train.travelMode)
        assertEquals("3 min", train.distanceToTurn)
        assertEquals("Exit: Westlake Station", train.primaryText)
        assertEquals("Next: Capitol Hill Station", train.secondaryText)

        // Real Google Maps transit walking leg ("Walk 28 min (1.9 km)" + "Departs 4:48 AM")
        val walkLeg = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "Walk 28 min (1.9 km)",
                text = "132nd St SE & Seattle Hill Rd · Departs 4:48 AM",
                subText = "Arrive 6:07 AM"
            )
        )
        assertNotNull(walkLeg)
        assertEquals(ManeuverType.TRANSIT_WALK, walkLeg!!.maneuver)
        assertEquals(TravelMode.WALKING, walkLeg.travelMode)
        assertEquals("1.9 km", walkLeg.distanceToTurn)
        assertEquals("Walk 28 min", walkLeg.secondaryText)
    }

    @Test
    fun `ignores non-maps packages malformed and non-navigation notifications`() {
        val wrongPkg = GoogleMapsNotificationParser.parse(
            RawNotificationInput(packageName = "com.example.other", title = "300 ft", text = "Turn left")
        )
        assertNull(wrongPkg)

        val empty = GoogleMapsNotificationParser.parse(mapsNotif())
        assertNull(empty)

        val nonNav = GoogleMapsNotificationParser.parse(
            mapsNotif(title = "Downloading offline map", text = "Seattle area", isOngoing = false, category = null)
        )
        assertNull(nonNav)
    }

    @Test
    fun `deduplicator suppresses identical consecutive payloads and allows changes`() {
        val dedup = NavStateDeduplicator()
        val first = GoogleMapsNotificationParser.parse(
            mapsNotif(title = "350 ft · Turn right", text = "NE 8th St", subText = "14 min · 6.2 mi · 11:42 PM"),
            nowMs = 1000L
        )!!
        val duplicateWithNewTimestamp = first.copy(timestampMs = 2000L)
        val distanceChanged = first.copy(timestampMs = 3000L, distanceToTurn = "250 ft")

        assertTrue(dedup.shouldEmitUpdate(first))
        assertFalse(dedup.shouldEmitUpdate(duplicateWithNewTimestamp))
        assertTrue(dedup.shouldEmitUpdate(distanceChanged))

        // Idle emitted once, then suppressed until next active update
        assertTrue(dedup.shouldEmitIdle())
        assertFalse(dedup.shouldEmitIdle())

        // Re-emitting the same update after going idle must succeed
        assertTrue(dedup.shouldEmitUpdate(distanceChanged))
    }

    @Test
    fun `infers walking cycling and driving travel modes`() {
        val walkByPace = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "200 ft · Turn left",
                text = "Pine St",
                subText = "18 min · 0.8 mi · 11:45 PM"
            )
        )!!
        assertEquals(TravelMode.WALKING, walkByPace.travelMode)

        val walkByCue = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "150 ft · Walk north",
                text = "Use the crosswalk",
                subText = "5 min · 0.2 mi · 11:32 PM"
            )
        )!!
        assertEquals(TravelMode.WALKING, walkByCue.travelMode)

        val cycle = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "0.2 mi · Turn right onto bike path",
                text = "Burke-Gilman Trail",
                subText = "15 min · 3.0 mi · 11:42 PM"
            )
        )!!
        assertEquals(TravelMode.CYCLING, cycle.travelMode)

        val carMode = GoogleMapsNotificationParser.parse(
            RawNotificationInput(
                packageName = GoogleMapsNotificationParser.GOOGLE_MAPS_PACKAGE,
                title = "150 ft · Walk street",
                text = "Downtown",
                subText = "15 min · 0.5 mi · 11:42 PM",
                isCarMode = true
            )
        )!!
        assertEquals(TravelMode.DRIVING, carMode.travelMode)
    }

    @Test
    fun `parses transit exit at stop without misclassifying as highway exit`() {
        val transitExit = GoogleMapsNotificationParser.parse(
            mapsNotif(
                title = "Exit at Bellevue TC",
                text = "Next stop: Mercer Island P&R · 4 stops",
                subText = "18 min · 5.4 mi · 11:46 PM"
            )
        )!!
        assertEquals(TravelMode.TRANSIT, transitExit.travelMode)
        assertEquals(ManeuverType.TRANSIT_TRAIN, transitExit.maneuver)
        assertEquals("4 stops", transitExit.distanceToTurn)
        assertEquals("Exit: Bellevue TC", transitExit.primaryText)
        assertEquals("Next: Mercer Island P&R", transitExit.secondaryText)
    }
}
