package com.custom.gmapsbridge.server

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

enum class SpeedUnitMode {
    AUTO,
    MPH,
    KMH
}

data class BridgeSettings(
    val bindAllInterfaces: Boolean = false,
    val port: Int = DEFAULT_PORT,
    val useTls: Boolean = false,
    val authToken: String = "",
    val serviceEnabled: Boolean = true,
    val speedUnitMode: SpeedUnitMode = SpeedUnitMode.AUTO,
    val showSpeedLimit: Boolean = false,
    val speedLimitAlertEnabled: Boolean = true,
    val speedLimitMargin: Int = 5,
    val setupCompleted: Boolean = false,
    val logNotifications: Boolean = false
) {
    val bindHost: String get() = if (bindAllInterfaces) "0.0.0.0" else "127.0.0.1"
    val displayHost: String get() = if (bindAllInterfaces) "0.0.0.0" else "127.0.0.1"
    val wsScheme: String get() = if (useTls) "wss" else "ws"
    val endpointUrl: String get() = "$wsScheme://$displayHost:$port/nav"

    companion object {
        const val DEFAULT_PORT = 18765
    }
}

class BridgePreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): BridgeSettings {
        val token = prefs.getString(KEY_TOKEN, "") ?: ""
        val unitName = prefs.getString(KEY_SPEED_UNIT_MODE, SpeedUnitMode.AUTO.name)
        val unitMode = runCatching { SpeedUnitMode.valueOf(unitName ?: SpeedUnitMode.AUTO.name) }
            .getOrDefault(SpeedUnitMode.AUTO)
        return BridgeSettings(
            bindAllInterfaces = prefs.getBoolean(KEY_BIND_ALL, false),
            port = prefs.getInt(KEY_PORT, BridgeSettings.DEFAULT_PORT),
            useTls = prefs.getBoolean(KEY_USE_TLS, false),
            authToken = token,
            serviceEnabled = prefs.getBoolean(KEY_SERVICE_ENABLED, true),
            speedUnitMode = unitMode,
            showSpeedLimit = prefs.getBoolean(KEY_SHOW_SPEED_LIMIT, false),
            speedLimitAlertEnabled = prefs.getBoolean(KEY_SPEED_LIMIT_ALERT, true),
            speedLimitMargin = prefs.getInt(KEY_SPEED_LIMIT_MARGIN, 5).coerceIn(0, 25),
            setupCompleted = prefs.getBoolean(KEY_SETUP_COMPLETED, false),
            logNotifications = prefs.getBoolean(KEY_LOG_NOTIFICATIONS, false)
        )
    }

    fun saveSetupCompleted(completed: Boolean): BridgeSettings {
        prefs.edit().putBoolean(KEY_SETUP_COMPLETED, completed).apply()
        return load()
    }

    fun isLogNotificationsEnabled(): Boolean =
        prefs.getBoolean(KEY_LOG_NOTIFICATIONS, false)

    fun saveLogNotifications(enabled: Boolean): BridgeSettings {
        prefs.edit().putBoolean(KEY_LOG_NOTIFICATIONS, enabled).apply()
        return load()
    }

    fun saveSpeedUnitMode(mode: SpeedUnitMode): BridgeSettings {
        prefs.edit().putString(KEY_SPEED_UNIT_MODE, mode.name).apply()
        return load()
    }

    fun saveShowSpeedLimit(enabled: Boolean): BridgeSettings {
        prefs.edit().putBoolean(KEY_SHOW_SPEED_LIMIT, enabled).apply()
        return load()
    }

    fun saveSpeedLimitAlertEnabled(enabled: Boolean): BridgeSettings {
        prefs.edit().putBoolean(KEY_SPEED_LIMIT_ALERT, enabled).apply()
        return load()
    }

    fun saveSpeedLimitMargin(margin: Int): BridgeSettings {
        prefs.edit().putInt(KEY_SPEED_LIMIT_MARGIN, margin.coerceIn(0, 25)).apply()
        return load()
    }

    fun saveServiceEnabled(enabled: Boolean): BridgeSettings {
        prefs.edit().putBoolean(KEY_SERVICE_ENABLED, enabled).apply()
        return load()
    }

    fun savePort(port: Int): BridgeSettings {
        val safePort = port.coerceIn(1024, 65535)
        prefs.edit().putInt(KEY_PORT, safePort).apply()
        return load()
    }

    fun saveBindAll(bindAll: Boolean): BridgeSettings {
        prefs.edit().putBoolean(KEY_BIND_ALL, bindAll).apply()
        return load()
    }

    fun saveUseTls(useTls: Boolean): BridgeSettings {
        prefs.edit().putBoolean(KEY_USE_TLS, useTls).apply()
        return load()
    }

    fun regenerateToken(): BridgeSettings {
        val next = generateToken()
        prefs.edit().putString(KEY_TOKEN, next).apply()
        return load()
    }

    fun clearToken(): BridgeSettings {
        prefs.edit().putString(KEY_TOKEN, "").apply()
        return load()
    }

    companion object {
        private const val PREFS_NAME = "gmaps_bridge_prefs"
        private const val KEY_PORT = "port"
        private const val KEY_BIND_ALL = "bind_all"
        private const val KEY_USE_TLS = "use_tls"
        private const val KEY_TOKEN = "auth_token"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_SPEED_UNIT_MODE = "speed_unit_mode"
        private const val KEY_SHOW_SPEED_LIMIT = "show_speed_limit"
        private const val KEY_SPEED_LIMIT_ALERT = "speed_limit_alert_enabled"
        private const val KEY_SPEED_LIMIT_MARGIN = "speed_limit_margin"
        private const val KEY_SETUP_COMPLETED = "setup_completed"
        private const val KEY_LOG_NOTIFICATIONS = "log_notifications"

        fun generateToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
