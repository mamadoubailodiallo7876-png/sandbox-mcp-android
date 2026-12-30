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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Foreground service keeping the hidden VirtualDisplay, local MCP server,
 * and optional online MCP WebSocket relay alive ONLY while started by the user.
 */
class SandboxService : Service() {

    private var mcpServer: McpServer? = null
    private var relayClient: RelayClient? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activityBadgeJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_RECONNECT_RELAY) {
            if (_isRunning.value) {
                relayClient?.stop()
                val server = mcpServer
                if (server != null) {
                    relayClient = RelayClient(applicationContext, server).also { it.start() }
                }
            }
            return START_STICKY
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

        val server = mcpServer ?: McpServer(applicationContext).also {
            it.start()
            mcpServer = it
        }

        if (relayClient == null) {
            relayClient = RelayClient(applicationContext, server).also { it.start() }
        }

        startActivityBadgeObserver()
        _isRunning.value = true
        return START_STICKY
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }

    private fun stopEverything() {
        activityBadgeJob?.cancel()
        activityBadgeJob = null
        clearActivityBadge()
        relayClient?.stop()
        relayClient = null
        mcpServer?.stop()
        mcpServer = null
        SandboxDisplayManager.stop()
        _isRunning.value = false
    }

    private fun startActivityBadgeObserver() {
        if (activityBadgeJob?.isActive == true) return
        activityBadgeJob = serviceScope.launch {
            McpServer.activePackages.collect { activePkgs ->
                updateActivityBadge(activePkgs)
            }
        }
    }

    private fun updateActivityBadge(activePkgs: Set<String>) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (activePkgs.isEmpty()) {
            manager.cancel(ACTIVITY_NOTIFICATION_ID)
            return
        }
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val count = activePkgs.size
        val summary = if (count == 1) {
            "1 application active en arrière-plan"
        } else {
            "$count applications actives en arrière-plan"
        }
        val badgeNotification = NotificationCompat.Builder(this, ACTIVITY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mcp_activity_dot)
            .setColor(0xFFEF4444.toInt())
            .setContentTitle("Activité MCP en cours")
            .setContentText(summary)
            .setContentIntent(openIntent)
            .setNumber(count)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setAutoCancel(false)
            .build()
        manager.notify(ACTIVITY_NOTIFICATION_ID, badgeNotification)
    }

    private fun clearActivityBadge() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(ACTIVITY_NOTIFICATION_ID)
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SandboxMCP Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Maintient l'écran virtuel caché et le serveur MCP actifs"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        runCatching { manager.deleteNotificationChannel("sandbox_mcp_activity_badge") }
        val activityChannel = NotificationChannel(
            ACTIVITY_CHANNEL_ID,
            "Activité MCP (Badge)",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Affiche un point rouge sur l'icône SandboxMCP lorsqu'une appli est pilotée par le MCP"
            setShowBadge(true)
            setSound(null, null)
            enableVibration(false)
            enableLights(true)
            lightColor = 0xFFEF4444.toInt()
        }
        manager.createNotificationChannel(activityChannel)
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

        val publicUrl = AppConfig.getPublicMcpUrl(this)
        val text = if (publicUrl.isNotBlank()) {
            "MCP en ligne actif"
        } else {
            "Écran virtuel actif (relais non configuré)"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("SandboxMCP actif")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Arrêter", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "sandbox_mcp_channel"
        private const val ACTIVITY_CHANNEL_ID = "sandbox_mcp_activity_badge_v2"
        private const val NOTIFICATION_ID = 4201
        private const val ACTIVITY_NOTIFICATION_ID = 4202
        const val ACTION_START = "com.sandboxmcp.app.ACTION_START"
        const val ACTION_STOP = "com.sandboxmcp.app.ACTION_STOP"
        const val ACTION_RECONNECT_RELAY = "com.sandboxmcp.app.ACTION_RECONNECT_RELAY"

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

        fun reconnectRelay(context: Context) {
            if (!_isRunning.value) return
            val intent = Intent(context, SandboxService::class.java).apply {
                action = ACTION_RECONNECT_RELAY
            }
            context.startService(intent)
        }
    }
}
