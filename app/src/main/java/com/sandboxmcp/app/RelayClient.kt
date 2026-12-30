package com.sandboxmcp.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Maintains an outbound encrypted WebSocket connection to the user's Cloudflare Worker relay
 * ONLY while SandboxService is running. Disconnects immediately when stopped.
 */
class RelayClient(
    private val context: Context,
    private val mcpServer: McpServer
) {
    private var scope: CoroutineScope? = null
    private var reconnectJob: Job? = null

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var shouldRun = false

    @Volatile
    private var reconnectAttempt = 0

    fun start() {
        val baseUrl = AppConfig.getRelayBaseUrl(context)
        if (baseUrl.isBlank()) {
            _state.value = "Non configuré"
            return
        }
        stop()
        shouldRun = true
        reconnectAttempt = 0
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        connectInternal()
    }

    fun stop() {
        shouldRun = false
        reconnectJob?.cancel()
        reconnectJob = null
        try {
            webSocket?.close(1000, "Stopped by user")
        } catch (_: Throwable) {
        }
        webSocket = null
        scope?.cancel()
        scope = null
        McpServer.clearActiveIndicators()
        val baseUrl = AppConfig.getRelayBaseUrl(context)
        _state.value = if (baseUrl.isBlank()) {
            "Non configuré"
        } else {
            "Hors ligne (appuie sur Exécuter)"
        }
    }

    private fun connectInternal() {
        if (!shouldRun) return
        val baseUrl = AppConfig.getRelayBaseUrl(context)
        if (baseUrl.isBlank()) {
            _state.value = "Non configuré"
            return
        }
        if (!baseUrl.startsWith("https://", ignoreCase = true)) {
            shouldRun = false
            _state.value = "URL relais invalide (HTTPS requis)"
            AppLogs.log("Relais MCP refusé : seul HTTPS/WSS est autorisé")
            return
        }
        val token = AppConfig.getToken(context)
        val wsBase = ("wss://" + baseUrl.substring("https://".length)).trimEnd('/')
        val wsUrl = "$wsBase/ws"
        _state.value = "Connexion au relais..."

        val request = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $token")
            .build()

        webSocket = sharedClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt = 0
                _state.value = "En ligne"
                AppLogs.log("MCP en ligne connecté au relais")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                scope?.launch {
                    handleIncomingFrame(ws, text)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket === ws) {
                    webSocket = null
                    McpServer.clearActiveIndicators()
                    scheduleReconnect("Déconnecté")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) {
                    webSocket = null
                    McpServer.clearActiveIndicators()
                    AppLogs.log("Relais MCP erreur: ${t.message}")
                    scheduleReconnect("Reconnexion au relais...")
                }
            }
        })
    }

    private suspend fun handleIncomingFrame(ws: WebSocket, text: String) {
        try {
            val json = JSONObject(text)
            if (json.optString("type") == "pong") return

            val requestId = json.optString("requestId")
            val rawBody = json.optString("body")
            if (requestId.isBlank()) return

            val (status, responseBody) = mcpServer.handleRawJsonRpc(rawBody)
            val reply = JSONObject().apply {
                put("requestId", requestId)
                put("status", status)
                put("body", responseBody)
            }
            ws.send(reply.toString())
        } catch (t: Throwable) {
            AppLogs.log("Relais MCP erreur frame: ${t.message}")
        }
    }

    private fun scheduleReconnect(label: String) {
        if (!shouldRun) {
            _state.value = "Hors ligne"
            return
        }
        val activeScope = scope ?: return
        reconnectJob?.cancel()
        val delayMs = (3_000L shl reconnectAttempt.coerceAtMost(4)).coerceAtMost(60_000L)
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(10)
        _state.value = "$label (${delayMs / 1000}s)"
        reconnectJob = activeScope.launch {
            delay(delayMs)
            if (shouldRun) {
                connectInternal()
            }
        }
    }

    companion object {
        private val sharedClient: OkHttpClient = OkHttpClient.Builder()
            .pingInterval(25, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        private val _state = MutableStateFlow("Hors ligne")
        val state: StateFlow<String> = _state.asStateFlow()
    }
}
