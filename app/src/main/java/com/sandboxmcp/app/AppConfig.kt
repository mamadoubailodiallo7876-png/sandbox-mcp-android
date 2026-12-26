package com.sandboxmcp.app

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

object AppConfig {
    private const val PREFS_NAME = "sandbox_mcp_prefs"
    private const val KEY_TOKEN = "mcp_token"
    private const val KEY_PORT = "mcp_port"
    private const val KEY_WIDTH = "display_width"
    private const val KEY_HEIGHT = "display_height"
    private const val KEY_DPI = "display_dpi"

    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 8080
    const val DEFAULT_WIDTH = 720
    const val DEFAULT_HEIGHT = 1280
    const val DEFAULT_DPI = 280

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getToken(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        return regenerateToken(context)
    }

    fun regenerateToken(context: Context): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        prefs(context).edit().putString(KEY_TOKEN, token).apply()
        return token
    }

    fun getPort(context: Context): Int = prefs(context).getInt(KEY_PORT, DEFAULT_PORT)

    fun getDisplayWidth(context: Context): Int = prefs(context).getInt(KEY_WIDTH, DEFAULT_WIDTH)

    fun getDisplayHeight(context: Context): Int = prefs(context).getInt(KEY_HEIGHT, DEFAULT_HEIGHT)

    fun getDisplayDpi(context: Context): Int = prefs(context).getInt(KEY_DPI, DEFAULT_DPI)

    fun getMcpUrl(context: Context): String = "http://$DEFAULT_HOST:${getPort(context)}/mcp"

    fun getClaudeCodeCommand(context: Context): String =
        "claude mcp add --transport http sandbox-mcp ${getMcpUrl(context)} --header \"Authorization: Bearer ${getToken(context)}\""
}
