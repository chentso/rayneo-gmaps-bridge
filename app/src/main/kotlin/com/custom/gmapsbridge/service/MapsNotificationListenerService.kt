package com.custom.gmapsbridge.service

import android.app.Notification
import android.app.UiModeManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.custom.gmapsbridge.parser.GoogleMapsNotificationParser
import com.custom.gmapsbridge.parser.ManeuverType
import com.custom.gmapsbridge.parser.RawNotificationInput
import com.custom.gmapsbridge.server.BridgePreferences

class MapsNotificationListenerService : NotificationListenerService() {

    @Volatile
    private var activeNavNotificationKey: String? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        BridgeStateHolder.setListenerConnected(true)
        // Inspect any already-active Google Maps notification on connect
        runCatching {
            activeNotifications?.firstOrNull {
                it.packageName == GoogleMapsNotificationParser.GOOGLE_MAPS_PACKAGE
            }?.let { processNotification(it) }
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        BridgeStateHolder.setListenerConnected(false)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName != GoogleMapsNotificationParser.GOOGLE_MAPS_PACKAGE) return
        processNotification(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName != GoogleMapsNotificationParser.GOOGLE_MAPS_PACKAGE) return
        val trackedKey = activeNavNotificationKey
        if (trackedKey != null) {
            if (sbn.key != trackedKey) return
            activeNavNotificationKey = null
            BridgeStateHolder.publishNavIdle(reason = "notification_cleared")
            return
        }
        if (sbn.isOngoing || sbn.notification.category == Notification.CATEGORY_NAVIGATION) {
            BridgeStateHolder.publishNavIdle(reason = "notification_cleared")
        }
    }

    private fun processNotification(sbn: StatusBarNotification) {
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()

        val iconHint = inferManeuverFromLargeIcon(notification)
        val uiModeManager = getSystemService(UiModeManager::class.java)
        val isCarMode = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_CAR

        val colorHex = if (notification.color != 0) String.format("#%08X", notification.color) else null
        val smallIconInfo = describeIcon(notification.smallIcon, sbn.packageName)
        @Suppress("DEPRECATION")
        val trackerIcon = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable("android.progressTrackerIcon", Icon::class.java)
        } else {
            extras.getParcelable("android.progressTrackerIcon") as? Icon
        }
        val trackerIconInfo = describeIcon(trackerIcon, sbn.packageName)

        val raw = RawNotificationInput(
            packageName = sbn.packageName,
            title = title,
            text = text,
            subText = subText,
            bigText = bigText,
            category = notification.category,
            isOngoing = sbn.isOngoing,
            iconHint = iconHint,
            isCarMode = isCarMode,
            colorHex = colorHex,
            channelId = notification.channelId,
            smallIconInfo = smallIconInfo,
            trackerIconInfo = trackerIconInfo
        )
        BridgeStateHolder.onRawNotificationCaptured(raw)

        val parsed = GoogleMapsNotificationParser.parse(raw)
        if (BridgePreferences(this).isLogNotificationsEnabled()) {
            NavNotificationLogger.log(this, raw, parsed)
        }
        if (parsed != null) {
            activeNavNotificationKey = sbn.key
            BridgeStateHolder.publishNavUpdate(parsed)
        }
    }

    private fun describeIcon(icon: Icon?, fallbackPkg: String): String? {
        if (icon == null) return null
        return runCatching {
            when (icon.type) {
                Icon.TYPE_RESOURCE -> {
                    val pkg = icon.resPackage.ifEmpty { fallbackPkg }
                    val resId = icon.resId
                    val resName = runCatching {
                        packageManager.getResourcesForApplication(pkg).getResourceEntryName(resId)
                    }.getOrNull()
                    if (resName != null) "res:$resName(0x${Integer.toHexString(resId)})"
                    else "res:0x${Integer.toHexString(resId)}"
                }
                Icon.TYPE_BITMAP, Icon.TYPE_ADAPTIVE_BITMAP -> "bitmap(type=${icon.type})"
                else -> "type=${icon.type}"
            }
        }.getOrNull()
    }

    /**
     * Lightweight fallback heuristic inspecting horizontal brightness bias of Google Maps'
     * white-on-transparent turn arrow `largeIcon` when text keywords are absent.
     */
    private fun inferManeuverFromLargeIcon(notification: Notification): ManeuverType? {
        return runCatching {
            val icon = notification.getLargeIcon() ?: return null
            val drawable = icon.loadDrawable(this) as? BitmapDrawable ?: return null
            val bmp = drawable.bitmap ?: return null
            classifyBitmapDirection(bmp)
        }.getOrNull()
    }

    private fun classifyBitmapDirection(bmp: Bitmap): ManeuverType? {
        val w = bmp.width
        val h = bmp.height
        if (w < 8 || h < 8) return null

        var leftWeight = 0L
        var rightWeight = 0L
        var totalPixels = 0L
        val topLimit = (h * 0.55f).toInt().coerceAtLeast(1)

        val stepX = (w / 24).coerceAtLeast(1)
        val stepY = (h / 24).coerceAtLeast(1)
        for (y in 0 until topLimit step stepY) {
            for (x in 0 until w step stepX) {
                val pixel = bmp.getPixel(x, y)
                val alpha = (pixel ushr 24) and 0xFF
                if (alpha > 128) {
                    totalPixels++
                    if (x < w / 2) leftWeight++ else rightWeight++
                }
            }
        }
        if (totalPixels < 8) return null
        val ratio = (rightWeight - leftWeight).toDouble() / totalPixels.toDouble()
        return when {
            ratio > 0.28 -> ManeuverType.RIGHT
            ratio < -0.28 -> ManeuverType.LEFT
            else -> ManeuverType.STRAIGHT
        }
    }
}
