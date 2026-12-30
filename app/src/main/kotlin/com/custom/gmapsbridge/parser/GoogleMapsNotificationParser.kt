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

        // 5. Infer travel mode (DRIVING / CYCLING / WALKING)
        val travelMode = inferTravelMode(
            combinedText = "$title $text $bigText",
            remainingTime = remainingTime,
            remainingDistance = remainingDistance,
            isCarMode = input.isCarMode
        )

        return NavUpdatePayload(
            timestampMs = nowMs,
            active = true,
            maneuver = maneuver,
            distanceToTurn = distanceToTurn,
            primaryText = primaryText,
            secondaryText = secondaryText,
            eta = eta,
            remainingTime = remainingTime,
            remainingDistance = remainingDistance,
            source = "google_maps",
            travelMode = travelMode
        )
    }

    fun inferTravelMode(
        combinedText: String,
        remainingTime: String,
        remainingDistance: String,
        isCarMode: Boolean
    ): TravelMode {
        if (isCarMode) return TravelMode.DRIVING

        val s = combinedText.lowercase()
        val hasWalkCue = s.contains("walk ") || s.contains("crosswalk") || s.contains("stairs") ||
            s.contains("pedestrian") || s.contains("footbridge") || s.contains("sidewalk") ||
            s.contains("footpath")
        if (hasWalkCue) return TravelMode.WALKING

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

        return TravelMode.DRIVING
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
