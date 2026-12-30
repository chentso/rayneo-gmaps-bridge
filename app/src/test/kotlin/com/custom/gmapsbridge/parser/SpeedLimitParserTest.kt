package com.custom.gmapsbridge.parser

import com.custom.gmapsbridge.service.OsmMaxSpeedParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedLimitParserTest {

    @Test
    fun `parses explicit mph and kmh osm maxspeed tags`() {
        assertEquals(45, OsmMaxSpeedParser.parseTagToMph("45 mph"))
        assertEquals(65, OsmMaxSpeedParser.parseTagToMph("65 MPH"))
        assertEquals(30, OsmMaxSpeedParser.parseTagToMph("50")) // 50 km/h -> 30 mph
        assertEquals(60, OsmMaxSpeedParser.parseTagToMph("100 km/h"))
        assertNull(OsmMaxSpeedParser.parseTagToMph("none"))
        assertNull(OsmMaxSpeedParser.parseTagToMph("signals"))
        assertNull(OsmMaxSpeedParser.parseTagToMph(""))
    }

    @Test
    fun `extracts highest maxspeed from overpass json`() {
        val json = """
            {"elements":[
              {"type":"way","id":1,"tags":{"maxspeed":"35 mph"}},
              {"type":"way","id":2,"tags":{"maxspeed":"60 mph"}}
            ]}
        """.trimIndent()
        assertEquals(60, OsmMaxSpeedParser.parseOverpassJsonToMph(json))
    }
}
