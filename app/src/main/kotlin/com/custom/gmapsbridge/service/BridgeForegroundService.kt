package com.custom.gmapsbridge.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.custom.gmapsbridge.BuildConfig
import com.custom.gmapsbridge.MainActivity
import com.custom.gmapsbridge.R
import com.custom.gmapsbridge.server.BridgePreferences
import com.custom.gmapsbridge.server.NavWebSocketServer
import com.custom.gmapsbridge.server.TlsCertificateManager

class BridgeForegroundService : Service() {

    private var wsServer: NavWebSocketServer? = null
    private var speedLimitProvider: SpeedLimitProvider? = null
    private var currentEndpoint: String = "ws://127.0.0.1:18765/nav"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServer()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification("Starting bridge server...", 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasLocationPerm =
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
            val fgType = if (hasLocationPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            isLocationForegroundActive = hasLocationPerm
            startForeground(NOTIFICATION_ID, notification, fgType)
        } else {
            isLocationForegroundActive = true
            startForeground(NOTIFICATION_ID, notification)
        }

        restartServer()
        return START_STICKY
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    private fun restartServer() {
        stopServer()
        val settings = BridgePreferences(this).load()
        currentEndpoint = settings.endpointUrl

        try {
            val tlsMaterial = if (settings.useTls) {
                TlsCertificateManager.getOrCreate(filesDir)
            } else {
                null
            }

            val server = NavWebSocketServer(
                bindHost = settings.bindHost,
                port = settings.port,
                authToken = settings.authToken,
                bridgeVersion = BuildConfig.VERSION_NAME,
                sslContext = tlsMaterial?.sslContext,
                onClientCountChanged = { count ->
                    BridgeStateHolder.updateClientCount(count)
                    updateNotification(currentEndpoint, count)
                },
                onClientMetaChanged = { clientVer, clientProto ->
                    BridgeStateHolder.updateClientMeta(clientVer, clientProto)
                }
            )
            server.start()
            wsServer = server
            val speedProvider = SpeedLimitProvider(this) { speed, limit, unit, roadClass ->
                BridgeStateHolder.onLiveSpeedUpdated(speed, limit, unit, roadClass)
            }
            speedProvider.updatePreferences(
                unitMode = settings.speedUnitMode,
                showSpeedLimit = settings.showSpeedLimit,
                speedLimitMargin = settings.speedLimitMargin
            )
            speedLimitProvider = speedProvider
            BridgeStateHolder.setHudPreferencesListener { unitMode, showLimit, margin ->
                speedProvider.updatePreferences(unitMode, showLimit, margin)
            }
            BridgeStateHolder.updateHudPreferences(
                unitMode = settings.speedUnitMode,
                showSpeedLimit = settings.showSpeedLimit,
                speedLimitAlertEnabled = settings.speedLimitAlertEnabled,
                speedLimitMargin = settings.speedLimitMargin
            )
            BridgeStateHolder.setGpsDemandListener { needed ->
                if (needed) speedProvider.start() else speedProvider.stop()
            }
            BridgeStateHolder.attachServer(
                server = server,
                endpointUrl = settings.endpointUrl,
                tlsFingerprint = tlsMaterial?.sha256Fingerprint
            )
            updateNotification(settings.endpointUrl, 0)
        } catch (e: Exception) {
            BridgeStateHolder.detachServer(error = e.message ?: "Failed to start server")
            updateNotification("Server error: ${e.message}", 0)
        }
    }

    private fun stopServer() {
        isLocationForegroundActive = false
        BridgeStateHolder.setGpsDemandListener(null)
        BridgeStateHolder.setHudPreferencesListener(null)
        speedLimitProvider?.shutdown()
        speedLimitProvider = null
        wsServer?.stop()
        wsServer = null
        BridgeStateHolder.detachServer(error = null)
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "RayNeo Nav Bridge Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the local WebSocket server active for RayNeo iO HUD"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(endpoint: String, clients: Int) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(endpoint, clients))
    }

    private fun buildNotification(endpoint: String, clients: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("GMaps → RayNeo Bridge Active")
            .setContentText("$endpoint • $clients client(s)")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.custom.gmapsbridge.action.START"
        const val ACTION_STOP = "com.custom.gmapsbridge.action.STOP"
        private const val CHANNEL_ID = "rayneo_nav_bridge_channel"
        private const val NOTIFICATION_ID = 18765

        @Volatile
        var isLocationForegroundActive: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
