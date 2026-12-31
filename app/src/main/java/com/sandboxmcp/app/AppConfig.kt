package com.sandboxmcp.app

import android.content.Context
import android.content.SharedPreferences
import android.view.WindowManager
import java.security.SecureRandom

object AppConfig {
    private const val PREFS_NAME = "sandbox_mcp_prefs"
    private const val KEY_WIDTH = "display_width"
    private const val KEY_HEIGHT = "display_height"
    private const val KEY_DPI = "display_dpi"
    private const val KEY_PINNED_APPS = "pinned_apps"
    private const val KEY_HIDDEN_SANDBOX_APPS = "hidden_sandbox_apps"
    private const val KEY_SANDBOX_USER_ID = "sandbox_user_id"
    private const val KEY_ISOLATION_ENABLED = "isolation_enabled"
    private const val KEY_RELAY_URL = "relay_base_url"
    private const val KEY_NATIVE_LAUNCH_MODE = "native_launch_mode"
    private const val KEY_SANDBOX_AV_MUTED = "sandbox_audio_mic_muted"
    private const val KEY_SANDBOX_CAMERA_DISABLED = "sandbox_camera_disabled"

    const val DEFAULT_WIDTH = 540
    const val DEFAULT_HEIGHT = 1280
    const val DEFAULT_DPI = 210
    const val DEFAULT_RELAY_URL = ""

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getToken(context: Context): String {
        val existing = SecureTokenStore.loadToken(prefs(context))
        if (!existing.isNullOrBlank()) return existing
        return regenerateToken(context)
    }

    @Synchronized
    fun regenerateToken(context: Context): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        SecureTokenStore.saveToken(prefs(context), token)
        return token
    }

    fun getDisplayWidth(context: Context): Int = prefs(context).getInt(KEY_WIDTH, DEFAULT_WIDTH)

    fun getDisplayHeight(context: Context): Int {
        val saved = prefs(context).getInt(KEY_HEIGHT, -1)
        if (saved > 0) return saved
        val width = getDisplayWidth(context)
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds = wm.maximumWindowMetrics.bounds
            val realW = minOf(bounds.width(), bounds.height())
            val realH = maxOf(bounds.width(), bounds.height())
            if (realW > 0 && realH > 0) {
                val computed = (width.toLong() * realH / realW).toInt()
                (computed and 1.inv()).coerceIn(720, 1800)
            } else {
                DEFAULT_HEIGHT
            }
        } catch (_: Throwable) {
            DEFAULT_HEIGHT
        }
    }

    fun getDisplayDpi(context: Context): Int = prefs(context).getInt(KEY_DPI, DEFAULT_DPI)

    fun getPinnedApps(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_PINNED_APPS, emptySet())?.toSet() ?: emptySet()

    fun setPinnedApps(context: Context, packages: Set<String>) {
        prefs(context).edit().putStringSet(KEY_PINNED_APPS, packages.toSet()).apply()
    }

    fun addPinnedApp(context: Context, packageName: String) {
        val current = getPinnedApps(context).toMutableSet()
        current.add(packageName)
        setPinnedApps(context, current)
    }

    fun removePinnedApp(context: Context, packageName: String) {
        val current = getPinnedApps(context).toMutableSet()
        current.remove(packageName)
        setPinnedApps(context, current)
    }

    fun getHiddenSandboxApps(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_HIDDEN_SANDBOX_APPS, emptySet())?.toSet() ?: emptySet()

    fun setHiddenSandboxApps(context: Context, packages: Set<String>) {
        prefs(context).edit().putStringSet(KEY_HIDDEN_SANDBOX_APPS, packages.toSet()).apply()
    }

    fun getSandboxUserId(context: Context): Int = prefs(context).getInt(KEY_SANDBOX_USER_ID, -1)

    fun setSandboxUserId(context: Context, userId: Int) {
        prefs(context).edit().putInt(KEY_SANDBOX_USER_ID, userId).apply()
    }

    fun isIsolationEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ISOLATION_ENABLED, true)

    fun setIsolationEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ISOLATION_ENABLED, enabled).apply()
    }

    fun isNativeLaunchMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NATIVE_LAUNCH_MODE, false)

    fun setNativeLaunchMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NATIVE_LAUNCH_MODE, enabled).apply()
    }

    fun isSandboxAudioMicMuted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SANDBOX_AV_MUTED, false)

    fun setSandboxAudioMicMuted(context: Context, muted: Boolean) {
        prefs(context).edit().putBoolean(KEY_SANDBOX_AV_MUTED, muted).apply()
    }

    fun isSandboxCameraDisabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SANDBOX_CAMERA_DISABLED, false)

    fun setSandboxCameraDisabled(context: Context, disabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SANDBOX_CAMERA_DISABLED, disabled).apply()
    }

    fun getRelayBaseUrl(context: Context): String {
        val stored = prefs(context).getString(KEY_RELAY_URL, DEFAULT_RELAY_URL)?.trim().orEmpty()
        if (stored.isEmpty()) return ""
        return SecurityValidators.validateRelayBaseUrl(stored).getOrDefault("")
    }

    fun setRelayBaseUrl(context: Context, url: String): Result<String> {
        val validated = SecurityValidators.validateRelayBaseUrl(url)
        validated.onSuccess { normalized ->
            prefs(context).edit().putString(KEY_RELAY_URL, normalized).apply()
        }
        return validated
    }

    fun getPublicMcpUrl(context: Context): String {
        val base = getRelayBaseUrl(context)
        if (base.isBlank()) return ""
        return "$base/mcp/${getToken(context)}"
    }
}
