package com.custom.gmapsbridge.service

import android.content.Context
import com.custom.gmapsbridge.parser.NavUpdatePayload
import com.custom.gmapsbridge.parser.RawNotificationInput
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
data class LoggedRawNotification(
    val title: String?,
    val text: String?,
    val bigText: String?,
    val subText: String?,
    val category: String?,
    val isOngoing: Boolean,
    val isCarMode: Boolean,
    val colorHex: String? = null,
    val channelId: String? = null,
    val smallIconInfo: String? = null,
    val trackerIconInfo: String? = null
)

@Serializable
data class LoggedParsedResult(
    val maneuver: String,
    val travelMode: String,
    val distanceToTurn: String,
    val primaryText: String,
    val secondaryText: String,
    val remainingTime: String,
    val remainingDistance: String,
    val eta: String
)

@Serializable
data class NavLogEntry(
    val time: String,
    val timestampMs: Long,
    val raw: LoggedRawNotification,
    val parsed: LoggedParsedResult?
)

/**
 * Opt-in local JSONL logger for raw Google Maps navigation notifications and their parsed output.
 * Deduplicates consecutive identical raw notifications and caps storage at [MAX_ENTRIES] lines.
 */
object NavNotificationLogger {
    private const val FILE_NAME = "nav_notification_log.jsonl"
    private const val MAX_ENTRIES = 500
    private val json = Json { encodeDefaults = true }

    @Volatile
    private var lastRawSignature: String? = null

    @Synchronized
    fun log(context: Context, raw: RawNotificationInput, parsed: NavUpdatePayload?) {
        val sig = listOf(
            raw.title.orEmpty(),
            raw.text.orEmpty(),
            raw.bigText.orEmpty(),
            raw.subText.orEmpty(),
            raw.category.orEmpty(),
            raw.isOngoing.toString(),
            raw.isCarMode.toString(),
            raw.colorHex.orEmpty(),
            raw.smallIconInfo.orEmpty(),
            raw.trackerIconInfo.orEmpty()
        ).joinToString("|")

        if (sig == lastRawSignature) return
        lastRawSignature = sig

        val now = System.currentTimeMillis()
        val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))
        val entry = NavLogEntry(
            time = timeStr,
            timestampMs = now,
            raw = LoggedRawNotification(
                title = raw.title,
                text = raw.text,
                bigText = raw.bigText,
                subText = raw.subText,
                category = raw.category,
                isOngoing = raw.isOngoing,
                isCarMode = raw.isCarMode,
                colorHex = raw.colorHex,
                channelId = raw.channelId,
                smallIconInfo = raw.smallIconInfo,
                trackerIconInfo = raw.trackerIconInfo
            ),
            parsed = parsed?.let {
                LoggedParsedResult(
                    maneuver = it.maneuver.name,
                    travelMode = it.travelMode.name,
                    distanceToTurn = it.distanceToTurn,
                    primaryText = it.primaryText,
                    secondaryText = it.secondaryText,
                    remainingTime = it.remainingTime,
                    remainingDistance = it.remainingDistance,
                    eta = it.eta
                )
            }
        )

        runCatching {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            val line = json.encodeToString(entry)
            file.appendText("$line\n")
            trimIfNeeded(file)
        }
    }

    @Synchronized
    fun readAll(context: Context): String {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.exists()) return ""
        return runCatching { file.readText() }.getOrDefault("")
    }

    @Synchronized
    fun readRecentLines(context: Context, limit: Int = 10): List<String> {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
            val lines = file.readLines().filter { it.isNotBlank() }
            lines.takeLast(limit).reversed()
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun entryCount(context: Context): Int {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.exists()) return 0
        return runCatching { file.readLines().count { it.isNotBlank() } }.getOrDefault(0)
    }

    @Synchronized
    fun clear(context: Context) {
        lastRawSignature = null
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        runCatching { if (file.exists()) file.delete() }
    }

    private fun trimIfNeeded(file: File) {
        val lines = file.readLines().filter { it.isNotBlank() }
        if (lines.size > MAX_ENTRIES) {
            val kept = lines.takeLast(MAX_ENTRIES)
            file.writeText(kept.joinToString("\n") + "\n")
        }
    }
}
