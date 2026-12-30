package com.custom.gmapsbridge.parser

/**
 * Parses Google Maps Android notifications (both phone-launched and phone-projected Android Auto)
 * into structured [NavUpdatePayload] frames and deduplicates unchanged consecutive updates.
 */
object GoogleMapsNotificationParser {
    const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"

    // Matches distances like "350 ft", "0.2 mi", "1.5 km", "200 m", "500 yd", "1,200 ft"
    private val DISTANCE_REGEX = Regex(
        """\b(\d+(?:[.,]\d+)?)\s*(ft|feet|yd|yds|yards?|m|meters?|metres?|mi|miles?|km|kilometers?|kilometres?)\b""",
        RegexOption.IGNORE_CASE
    )

    // Matches remaining time like "14 min", "1 hr 25 min", "2 h 5 min", "45 sec"
    private val REMAINING_TIME_REGEX = Regex(
        """\b(?:\d+\s*(?:hr|hrs|h|hour|hours)\s*)?\d+\s*(?:min|mins|m|minute|minutes|sec)\b""",
        RegexOption.IGNORE_CASE
    )

    // Matches ETA like "11:42 PM", "23:42", "ETA 11:42 PM", "8:05 AM ETA"
    private val ETA_REGEX = Regex(
        """\b(\d{1,2}:\d{2}(?:\s*[AP]M)?)\b""",
        RegexOption.IGNORE_CASE
    )

    // Matches transit stop counts like "4 stops", "1 stop"
    private val STOPS_REGEX = Regex(
        """\b(\d+\s*stops?)\b""",
        RegexOption.IGNORE_CASE
    )

    // Matches transit board/depart/ride cues
    private val TRANSIT_ACTION_REGEX = Regex(
        """\b(board|get off|exit at|alight at|ride\s+\d+\s+stops?|transfer to|next stop|departs?|platform\s+\w+|take\s+(?:the\s+)?(?:bus|train|subway|metro|tram|light rail|streetcar))\b""",
        RegexOption.IGNORE_CASE
    )

    // Matches transit exit / boarding / current / next stop names
    private val EXIT_STOP_REGEX = Regex(
        """\b(?:get off at|exit at|alight at)\s+([^·•|\n]+?)(?:\s*(?:·|•|\||$|\n))""",
        RegexOption.IGNORE_CASE
    )
    private val BOARD_STOP_REGEX = Regex(
        """\bboard(?:\s+[^·•|\n]+?)?\s+at\s+([^·•|\n]+?)(?:\s*(?:·|•|\||$|\n))""",
        RegexOption.IGNORE_CASE
    )
    private val NEXT_STOP_REGEX = Regex(
        """\b(?:next stop(?:\s*[:\-])?|approaching)\s+([^·•|\n]+?)(?:\s*(?:·|•|\||$|\n))""",
        RegexOption.IGNORE_CASE
    )
    private val CURRENT_STOP_REGEX = Regex(
        """\b(?:current stop(?:\s*[:\-])?|now at)\s+([^·•|\n]+?)(?:\s*(?:·|•|\||$|\n))""",
        RegexOption.IGNORE_CASE
    )

    private val NON_NAV_TITLES = listOf(
        "downloading",
        "offline map",
        "timeline",
        "review",
        "rate ",
        "your contribution",
        "traffic nearby"
    )

    fun parse(
        input: RawNotificationInput,
        nowMs: Long = System.currentTimeMillis()
    ): NavUpdatePayload? {
        if (input.packageName != GOOGLE_MAPS_PACKAGE) return null

        val title = clean(input.title)
        val text = clean(input.text)
        val bigText = clean(input.bigText)
        val subText = clean(input.subText)

        if (title.isEmpty() && text.isEmpty() && bigText.isEmpty() && subText.isEmpty()) {
            return null
        }

        // Reject obvious non-navigation notifications from Google Maps
        val combinedLower = "$title $text $subText".lowercase()
        if (!input.isOngoing && input.category != "navigation") {
            return null
        }
        if (NON_NAV_TITLES.any { combinedLower.contains(it) }) {
            return null
        }

        // 1. Extract distance to next turn from title first, then text/bigText
        val distanceFromTitle = extractFirstDistance(title)
        val distanceToTurn = distanceFromTitle
            ?: extractFirstDistance(text)
            ?: ""

        // 2. Parse maneuver prioritizing title -> text -> bigText -> iconHint
        // so secondary lane guidance ("Keep right at the fork") never overrides a primary turn ("Turn right").
        val maneuver = classifyManeuver(title).takeIf { it != ManeuverType.UNKNOWN }
            ?: classifyManeuver(text).takeIf { it != ManeuverType.UNKNOWN }
            ?: classifyManeuver(bigText).takeIf { it != ManeuverType.UNKNOWN }
            ?: input.iconHint
            ?: ManeuverType.UNKNOWN

        // 3. Extract primary street / instruction text and secondary text
        val (primaryText, secondaryText) = extractPrimaryAndSecondary(
            title = title,
            text = text,
            bigText = bigText,
            distanceFromTitle = distanceFromTitle
        )

        // 4. Parse subText (commonly "14 min · 6.2 mi · 11:42 PM ETA" or "14 min (6.2 mi) · 11:42 PM")
        val (remainingTime, remainingDistance, eta) = parseSubText(subText)

        // Must have at least a maneuver, distance, or primary street/instruction to be valid nav
        if (maneuver == ManeuverType.UNKNOWN && distanceToTurn.isEmpty() && primaryText.isEmpty()) {
            return null
        }

        // 5. Infer travel mode (DRIVING / CYCLING / WALKING / TRANSIT / UNKNOWN)
        val combinedText = "$title $text $bigText"
        val travelMode = inferTravelMode(
            combinedText = combinedText,
            remainingTime = remainingTime,
            remainingDistance = remainingDistance,
            isCarMode = input.isCarMode,
            maneuver = maneuver,
            colorHex = input.colorHex
        )

        // For transit legs without a physical turn distance, surface "4 stops" or "3 min" in the big distance slot
        val effectiveDistance = if (distanceToTurn.isEmpty() && travelMode == TravelMode.TRANSIT) {
            STOPS_REGEX.find(combinedText)?.groupValues?.get(1)?.trim()
                ?: REMAINING_TIME_REGEX.find(title)?.value?.trim()
                ?: REMAINING_TIME_REGEX.find(text)?.value?.trim()
                ?: ""
        } else {
            distanceToTurn
        }

        // For transit legs, format exit/boarding stop and current/next stop cleanly when present
        val (finalPrimary, finalSecondary) = if (travelMode == TravelMode.TRANSIT) {
            formatTransitStops(
                combinedLines = listOf(title, text, bigText).filter { it.isNotEmpty() }.joinToString("\n"),
                fallbackPrimary = primaryText,
                fallbackSecondary = secondaryText
            )
        } else {
            primaryText to secondaryText
        }

        return NavUpdatePayload(
            timestampMs = nowMs,
            active = true,
            maneuver = maneuver,
            distanceToTurn = effectiveDistance,
            primaryText = finalPrimary,
            secondaryText = finalSecondary,
            eta = eta,
            remainingTime = remainingTime,
            remainingDistance = remainingDistance,
            source = "google_maps",
            travelMode = travelMode
        )
    }

    private fun formatTransitStops(
        combinedLines: String,
        fallbackPrimary: String,
        fallbackSecondary: String
    ): Pair<String, String> {
        val exitStop = EXIT_STOP_REGEX.find(combinedLines)?.groupValues?.get(1)?.trim()
        val boardStop = if (exitStop == null) {
            BOARD_STOP_REGEX.find(combinedLines)?.groupValues?.get(1)?.trim()
        } else {
            null
        }
        val currentStop = CURRENT_STOP_REGEX.find(combinedLines)?.groupValues?.get(1)?.trim()
        val nextStop = NEXT_STOP_REGEX.find(combinedLines)?.groupValues?.get(1)?.trim()

        val destLabel = when {
            !exitStop.isNullOrEmpty() -> "Exit: $exitStop"
            !boardStop.isNullOrEmpty() -> "Board: $boardStop"
            else -> null
        }
        val liveStopLabel = when {
            !currentStop.isNullOrEmpty() -> "Now: $currentStop"
            !nextStop.isNullOrEmpty() -> "Next: $nextStop"
            else -> null
        }

        return when {
            destLabel != null && liveStopLabel != null -> destLabel to liveStopLabel
            destLabel != null -> destLabel to (fallbackSecondary.ifEmpty { fallbackPrimary }.takeIf { it != destLabel }.orEmpty())
            liveStopLabel != null -> fallbackPrimary to liveStopLabel
            else -> fallbackPrimary to fallbackSecondary
        }
    }

    fun inferTravelMode(
        combinedText: String,
        remainingTime: String,
        remainingDistance: String,
        isCarMode: Boolean,
        maneuver: ManeuverType = ManeuverType.UNKNOWN,
        colorHex: String? = null
    ): TravelMode {
        if (isCarMode) return TravelMode.DRIVING

        if (maneuver == ManeuverType.TRANSIT_WALK) {
            return TravelMode.WALKING
        }

        if (maneuver == ManeuverType.TRANSIT_BUS || maneuver == ManeuverType.TRANSIT_TRAIN) {
            return TravelMode.TRANSIT
        }

        val s = combinedText.lowercase()
        val hasWalkCue = s.contains("walk ") || s.contains("crosswalk") || s.contains("stairs") ||
            s.contains("pedestrian") || s.contains("footbridge") || s.contains("sidewalk") ||
            s.contains("footpath")
        if (hasWalkCue) return TravelMode.WALKING

        if (TRANSIT_ACTION_REGEX.containsMatchIn(s) || colorHex.equals("#FF2D90A0", ignoreCase = true)) {
            return TravelMode.TRANSIT
        }

        val hasCycleCue = s.contains("bike ") || s.contains("bicycle") || s.contains("cycle ") ||
            s.contains("bike lane") || s.contains("bike path") || s.contains("cycling")
        if (hasCycleCue) return TravelMode.CYCLING

        val hasDrivingCue = s.contains("exit ") || s.contains("merge") || s.contains("freeway") ||
            s.contains("highway") || s.contains("toll") || s.contains("use left 2") ||
            s.contains("use right 2") || Regex("""\bi-\d+\b""").containsMatchIn(s)
        if (hasDrivingCue) return TravelMode.DRIVING

        val paceMph = estimateTripPaceMph(remainingDistance, remainingTime)
        if (paceMph != null) {
            if (paceMph <= 4.8) return TravelMode.WALKING
            if (paceMph >= 18.0) return TravelMode.DRIVING
        }

        return TravelMode.UNKNOWN
    }

    private fun estimateTripPaceMph(remainingDistance: String, remainingTime: String): Double? {
        if (remainingDistance.isBlank() || remainingTime.isBlank()) return null
        val distMatch = DISTANCE_REGEX.find(remainingDistance) ?: return null
        val distVal = distMatch.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        val miles = when (normalizeUnit(distMatch.groupValues[2])) {
            "mi" -> distVal
            "km" -> distVal * 0.621371
            "m" -> distVal * 0.000621371
            "ft" -> distVal / 5280.0
            "yd" -> distVal / 1760.0
            else -> return null
        }

        val hoursMatch = Regex("""(\d+)\s*(?:hr|hrs|h|hour|hours)""", RegexOption.IGNORE_CASE).find(remainingTime)
        val minsMatch = Regex("""(\d+)\s*(?:min|mins|minute|minutes)""", RegexOption.IGNORE_CASE).find(remainingTime)
        val hours = (hoursMatch?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0) +
            ((minsMatch?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0) / 60.0)
        if (hours <= 0.01) return null
        return miles / hours
    }

    fun classifyManeuver(raw: String): ManeuverType {
        val s = raw.lowercase()
        if (s.isBlank()) return ManeuverType.UNKNOWN

        // Arrival
        if (s.contains("arrive") || s.contains("arrived") || s.contains("destination is") ||
            s.contains("you have reached") || s.contains("destination on")
        ) {
            return ManeuverType.ARRIVE
        }

        // Ferry
        if (s.contains("ferry")) {
            return ManeuverType.FERRY
        }

        // Public transit (bus / train / subway / light rail / transfer)
        // Skip if this is clearly a walking leg to/from a stop (e.g. "Walk 3 min to Bus 550" or "Turn left toward Platform 2")
        val isWalkingTurnLeg = s.contains("walk ") || s.contains("turn left") || s.contains("turn right") ||
            s.contains("head ") || s.contains("crosswalk")
        if (!isWalkingTurnLeg && TRANSIT_ACTION_REGEX.containsMatchIn(s)) {
            val isBus = Regex("""\b(bus|coach|shuttle)\b""").containsMatchIn(s)
            return if (isBus) ManeuverType.TRANSIT_BUS else ManeuverType.TRANSIT_TRAIN
        }

        // Roundabout / traffic circle
        if (s.contains("roundabout") || s.contains("traffic circle") || s.contains("rotary")) {
            return ManeuverType.ROUNDABOUT
        }

        // U-turn
        if (s.contains("u-turn") || s.contains("u turn") || s.contains("make a u")) {
            return if (s.contains("right")) ManeuverType.U_TURN_RIGHT else ManeuverType.U_TURN_LEFT
        }

        // Highway exits (check before plain left/right)
        if (s.contains("exit") || s.contains("take ramp") || s.contains("off-ramp") || s.contains("off ramp")) {
            return when {
                s.contains("left") -> ManeuverType.EXIT_LEFT
                s.contains("right") -> ManeuverType.EXIT_RIGHT
                else -> ManeuverType.EXIT_RIGHT
            }
        }

        // Merge
        if (s.contains("merge")) {
            return ManeuverType.MERGE
        }

        // Sharp turns
        if (s.contains("sharp left")) return ManeuverType.SHARP_LEFT
        if (s.contains("sharp right")) return ManeuverType.SHARP_RIGHT

        // Slight / keep / bear turns
        if (s.contains("slight left") || s.contains("keep left") || s.contains("bear left")) {
            return ManeuverType.SLIGHT_LEFT
        }
        if (s.contains("slight right") || s.contains("keep right") || s.contains("bear right")) {
            return ManeuverType.SLIGHT_RIGHT
        }

        // Standard left / right turns
        if (s.contains("turn left") || s.contains("left onto") || s.contains("left toward") ||
            Regex("""\bleft\b""").containsMatchIn(s)
        ) {
            return ManeuverType.LEFT
        }
        if (s.contains("turn right") || s.contains("right onto") || s.contains("right toward") ||
            Regex("""\bright\b""").containsMatchIn(s)
        ) {
            return ManeuverType.RIGHT
        }

        // Straight / continue / head
        if (s.contains("continue") || s.contains("straight") || s.contains("head ") ||
            s.contains("proceed") || s.contains("stay on")
        ) {
            return ManeuverType.STRAIGHT
        }

        // Walking overview leg (e.g. "Walk 28 min (1.9 km)" during a transit commute)
        if (Regex("""\bwalk(?:ing)?\b""").containsMatchIn(s)) {
            return ManeuverType.TRANSIT_WALK
        }

        return ManeuverType.UNKNOWN
    }

    private fun extractFirstDistance(text: String): String? {
        if (text.isEmpty()) return null
        val match = DISTANCE_REGEX.find(text) ?: return null
        val number = match.groupValues[1]
        val unit = normalizeUnit(match.groupValues[2])
        return "$number $unit"
    }

    private fun normalizeUnit(raw: String): String = when (raw.lowercase()) {
        "ft", "feet" -> "ft"
        "yd", "yds", "yard", "yards" -> "yd"
        "m", "meter", "meters", "metre", "metres" -> "m"
        "mi", "mile", "miles" -> "mi"
        "km", "kilometer", "kilometers", "kilometre", "kilometres" -> "km"
        else -> raw.lowercase()
    }

    private fun extractPrimaryAndSecondary(
        title: String,
        text: String,
        bigText: String,
        distanceFromTitle: String?
    ): Pair<String, String> {
        // Common Google Maps layout A:
        //   title = "350 ft · Turn right"  or  "350 ft"
        //   text  = "NE 8th St"
        //   bigText = "NE 8th St\nKeep right at the fork"
        val titleRemainder = if (distanceFromTitle != null) {
            title.replace(DISTANCE_REGEX, "")
                .replace(Regex("""\(\s*\)"""), "")
                .replace(Regex("""\s{2,}"""), " ")
                .trim(' ', '·', '-', '•', ',', ':')
        } else {
            title
        }

        val bigLines = bigText.lines().map { it.trim() }.filter { it.isNotEmpty() }

        val primary = when {
            text.isNotEmpty() && extractFirstDistance(text) != text -> text
            bigLines.isNotEmpty() -> bigLines.first()
            titleRemainder.isNotEmpty() -> titleRemainder
            else -> title
        }

        val secondary = when {
            bigLines.size >= 2 && bigLines[1] != primary -> bigLines[1]
            titleRemainder.isNotEmpty() && titleRemainder != primary -> titleRemainder
            else -> ""
        }

        return primary to secondary
    }

    private fun parseSubText(subText: String): Triple<String, String, String> {
        if (subText.isEmpty()) return Triple("", "", "")

        val parts = subText.split("·", "•", "|", "—")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        var remainingTime = ""
        var remainingDistance = ""
        var eta = ""

        for (part in parts) {
            val etaMatch = ETA_REGEX.find(part)
            if (etaMatch != null && eta.isEmpty()) {
                eta = etaMatch.groupValues[1].trim()
                continue
            }
            val timeMatch = REMAINING_TIME_REGEX.find(part)
            if (timeMatch != null && remainingTime.isEmpty()) {
                remainingTime = timeMatch.value.trim()
                // Handle "14 min (6.2 mi)" in same segment
                val inlineDist = extractFirstDistance(part)
                if (inlineDist != null && remainingDistance.isEmpty()) {
                    remainingDistance = inlineDist
                }
                continue
            }
            val distMatch = extractFirstDistance(part)
            if (distMatch != null && remainingDistance.isEmpty()) {
                remainingDistance = distMatch
            }
        }

        // Fallback scans over full subText if separator-based split missed anything
        if (remainingTime.isEmpty()) {
            remainingTime = REMAINING_TIME_REGEX.find(subText)?.value?.trim().orEmpty()
        }
        if (remainingDistance.isEmpty()) {
            remainingDistance = extractFirstDistance(subText).orEmpty()
        }
        if (eta.isEmpty()) {
            eta = ETA_REGEX.find(subText)?.groupValues?.get(1)?.trim().orEmpty()
        }

        return Triple(remainingTime, remainingDistance, eta)
    }

    private fun clean(value: String?): String =
        value?.replace('\u00A0', ' ')?.trim().orEmpty()
}

/**
 * Suppresses consecutive identical [NavUpdatePayload] frames and redundant [NavIdlePayload] frames
 * so the RayNeo glasses do not flicker or waste BLE bandwidth.
 */
class NavStateDeduplicator {
    private var lastUpdateKey: String? = null
    private var isCurrentlyIdle: Boolean = true

    @Synchronized
    fun shouldEmitUpdate(payload: NavUpdatePayload): Boolean {
        val key = payload.contentKey()
        if (!isCurrentlyIdle && key == lastUpdateKey) {
            return false
        }
        lastUpdateKey = key
        isCurrentlyIdle = false
        return true
    }

    @Synchronized
    fun shouldEmitIdle(): Boolean {
        if (isCurrentlyIdle) return false
        isCurrentlyIdle = true
        lastUpdateKey = null
        return true
    }

    @Synchronized
    fun reset() {
        lastUpdateKey = null
        isCurrentlyIdle = true
    }
}
