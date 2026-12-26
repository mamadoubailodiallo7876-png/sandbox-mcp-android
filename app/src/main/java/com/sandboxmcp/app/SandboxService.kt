package com.sandboxmcp.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Foreground service keeping both the hidden VirtualDisplay and the local MCP server
 * alive while the user switches to Termux / Claude Code.
 */
class SandboxService : Service() {

    private var mcpServer: McpServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            stopSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        ShizukuBridge.init(applicationContext)
        if (ShizukuBridge.hasPermission()) {
            ShizukuBridge.bindShellService()
        }

        SandboxDisplayManager.start(applicationContext)

        if (mcpServer == null) {
            mcpServer = McpServer(applicationContext).also { it.start() }
        }

        _isRunning.value = true
        return START_STICKY
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }

    private fun stopEverything() {
        mcpServer?.stop()
        mcpServer = null
        SandboxDisplayManager.stop()
        _isRunning.value = false
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SandboxMCP Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Maintient l'écran virtuel caché et le serveur MCP local actifs"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SandboxService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val url = AppConfig.getMcpUrl(this)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("SandboxMCP actif")
            .setContentText("MCP local sur $url")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Arrêter", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "sandbox_mcp_channel"
        private const val NOTIFICATION_ID = 4201
        const val ACTION_START = "com.sandboxmcp.app.ACTION_START"
        const val ACTION_STOP = "com.sandboxmcp.app.ACTION_STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, SandboxService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SandboxService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }
}
