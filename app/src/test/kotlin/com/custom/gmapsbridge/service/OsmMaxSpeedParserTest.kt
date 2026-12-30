package com.custom.gmapsbridge.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OsmMaxSpeedParserTest {

    @Test
    fun `parses maxspeed in mph and kmh and detects US coordinates`() {
        val json = """
            {
              "elements": [
                {"type":"way","id":101,"tags":{"highway":"residential","maxspeed":"25 mph"}}
              ]
            }
        """.trimIndent()

        assertEquals(25, OsmMaxSpeedParser.parseOverpassJsonToMph(json))
        assertEquals(40, OsmMaxSpeedParser.parseOverpassJson(json, useMetric = true))
        assertEquals(80, OsmMaxSpeedParser.parseTag("80", useMetric = true))
        assertEquals(50, OsmMaxSpeedParser.parseTag("80", useMetric = false))
        assertTrue(OsmMaxSpeedParser.isLikelyUsCoordinates(47.6105, -122.2015)) // Bellevue, WA
        assertFalse(OsmMaxSpeedParser.isLikelyUsCoordinates(35.6762, 139.6503)) // Tokyo
        assertFalse(OsmMaxSpeedParser.isLikelyUsCoordinates(49.2827, -123.1207)) // Vancouver, BC
    }
}
