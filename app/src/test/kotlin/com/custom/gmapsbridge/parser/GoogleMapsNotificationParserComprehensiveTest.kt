package com.custom.gmapsbridge.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GoogleMapsNotificationParserComprehensiveTest {

    private fun notif(
        title: String? = null,
        text: String? = null,
        bigText: String? = null,
        subText: String? = null,
        category: String? = "navigation",
        isOngoing: Boolean = true,
        iconHint: ManeuverType? = null,
        isCarMode: Boolean = false,
        colorHex: String? = "#FF136E39"
    ) = RawNotificationInput(
        packageName = GoogleMapsNotificationParser.GOOGLE_MAPS_PACKAGE,
        title = title,
        text = text,
        bigText = bigText,
        subText = subText,
        category = category,
        isOngoing = isOngoing,
        iconHint = iconHint,
        isCarMode = isCarMode,
        colorHex = colorHex
    )

    @Test
    fun `classifies every supported driving maneuver accurately`() {
        val cases = listOf(
            "Head north on Main St" to ManeuverType.STRAIGHT,
            "Continue straight on 5th Ave" to ManeuverType.STRAIGHT,
            "Slight left onto SR-520" to ManeuverType.SLIGHT_LEFT,
            "Keep left at the fork" to ManeuverType.SLIGHT_LEFT,
            "Bear right toward I-5" to ManeuverType.SLIGHT_RIGHT,
            "Turn left onto Pine St" to ManeuverType.LEFT,
            "Turn right onto NE 8th St" to ManeuverType.RIGHT,
            "Sharp left onto 4th Ave" to ManeuverType.SHARP_LEFT,
            "Sharp right onto Pike St" to ManeuverType.SHARP_RIGHT,
            "Make a U-turn at 116th Ave" to ManeuverType.U_TURN_LEFT,
            "Make a U-turn right" to ManeuverType.U_TURN_RIGHT,
            "At the roundabout, take the 2nd exit" to ManeuverType.ROUNDABOUT,
            "Merge onto I-90 E" to ManeuverType.MERGE,
            "Take exit 13B on the right" to ManeuverType.EXIT_RIGHT,
            "Take left exit onto WA-520 W" to ManeuverType.EXIT_LEFT,
            "Take the Bainbridge Ferry" to ManeuverType.FERRY,
            "You have reached your destination" to ManeuverType.ARRIVE,
            "Destination is on the right" to ManeuverType.ARRIVE
        )
        for ((text, expected) in cases) {
            assertEquals("Failed for '$text'", expected, GoogleMapsNotificationParser.classifyManeuver(text))
        }
    }

    @Test
    fun `parses real Pixel transit walking leg with empty parens stripped`() {
        val result = GoogleMapsNotificationParser.parse(
            notif(
                title = "Walk 28 min (1.9 km)",
                text = "132nd St SE & Seattle Hill Rd · Departs 4:48 AM",
                subText = "Arrive 6:07 AM",
                colorHex = "#FF2D90A0"
            )
        )
        assertNotNull(result)
        assertEquals(ManeuverType.TRANSIT_WALK, result!!.maneuver)
        assertEquals(TravelMode.WALKING, result.travelMode)
        assertEquals("1.9 km", result.distanceToTurn)
        assertEquals("132nd St SE & Seattle Hill Rd · Departs 4:48 AM", result.primaryText)
        assertEquals("Walk 28 min", result.secondaryText)
        assertEquals("6:07 AM", result.eta)
    }

    @Test
    fun `parses transit bus and train legs with exit board current and next stops`() {
        val bus = GoogleMapsNotificationParser.parse(
            notif(
                title = "Take Bus 550 · 4 stops",
                text = "Get off at Bellevue TC · Next stop: Mercer Island P&R",
                subText = "18 min · 5.4 mi · 11:46 PM",
                colorHex = "#FF2D90A0"
            )
        )!!
        assertEquals(ManeuverType.TRANSIT_BUS, bus.maneuver)
        assertEquals(TravelMode.TRANSIT, bus.travelMode)
        assertEquals("4 stops", bus.distanceToTurn)
        assertEquals("Exit: Bellevue TC", bus.primaryText)
        assertEquals("Next: Mercer Island P&R", bus.secondaryText)

        val train = GoogleMapsNotificationParser.parse(
            notif(
                title = "Board Link 1 Line at Westlake Station",
                text = "Current stop: Capitol Hill · 3 stops",
                subText = "12 min · 11:50 PM",
                colorHex = "#FF2D90A0"
            )
        )!!
        assertEquals(ManeuverType.TRANSIT_TRAIN, train.maneuver)
        assertEquals(TravelMode.TRANSIT, train.travelMode)
        assertEquals("3 stops", train.distanceToTurn)
        assertEquals("Board: Westlake Station", train.primaryText)
        assertEquals("Now: Capitol Hill", train.secondaryText)

        val alight = GoogleMapsNotificationParser.parse(
            notif(
                title = "Alight at SeaTac Airport Station",
                text = "2 stops",
                subText = "8 min · 12:05 PM",
                colorHex = "#FF2D90A0"
            )
        )!!
        assertEquals(ManeuverType.TRANSIT_TRAIN, alight.maneuver)
        assertEquals(TravelMode.TRANSIT, alight.travelMode)
        assertEquals("Exit: SeaTac Airport Station", alight.primaryText)
    }

    @Test
    fun `returns UNKNOWN travel mode when stationary notification has no mode signals`() {
        val stationary = GoogleMapsNotificationParser.parse(
            notif(
                title = "Head north",
                text = "NE 8th St",
                subText = "Arrive 12:04 AM"
            )
        )!!
        assertEquals(ManeuverType.STRAIGHT, stationary.maneuver)
        assertEquals(TravelMode.UNKNOWN, stationary.travelMode)
    }

    @Test
    fun `prioritizes title maneuver over secondary lane text and uses iconHint fallback`() {
        val turnOverLane = GoogleMapsNotificationParser.parse(
            notif(
                title = "350 ft · Turn right",
                text = "NE 8th St",
                bigText = "NE 8th St\nKeep left after intersection",
                subText = "14 min · 6.2 mi · 11:42 PM"
            )
        )!!
        assertEquals(ManeuverType.RIGHT, turnOverLane.maneuver)

        val iconFallback = GoogleMapsNotificationParser.parse(
            notif(
                title = "200 m",
                text = "Robson St",
                subText = "5 min · 1.2 km · 23:42",
                iconHint = ManeuverType.LEFT
            )
        )!!
        assertEquals(ManeuverType.LEFT, iconFallback.maneuver)
        assertEquals("200 m", iconFallback.distanceToTurn)
        assertEquals("23:42", iconFallback.eta)
    }

    @Test
    fun `parses metric units multi-hour time non-breaking spaces and rejects non-nav alerts`() {
        val metric = GoogleMapsNotificationParser.parse(
            notif(
                title = "1,200\u00A0ft · Merge",
                text = "I-5 N",
                subText = "1 hr 25 min (78.5 km) · 8:05 AM ETA"
            )
        )!!
        assertEquals("1,200 ft", metric.distanceToTurn)
        assertEquals("1 hr 25 min", metric.remainingTime)
        assertEquals("78.5 km", metric.remainingDistance)
        assertEquals("8:05 AM", metric.eta)
        assertEquals(TravelMode.DRIVING, metric.travelMode)

        val rejectedTitles = listOf(
            "Downloading offline map",
            "Rate your visit to Coffee Shop",
            "Your contribution reached 100 views",
            "Traffic nearby on I-405"
        )
        for (t in rejectedTitles) {
            assertNull("Should reject '$t'", GoogleMapsNotificationParser.parse(notif(title = t, text = "Details")))
        }
    }
}
