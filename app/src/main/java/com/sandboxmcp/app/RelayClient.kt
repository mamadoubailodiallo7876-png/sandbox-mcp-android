package com.sandboxmcp.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var scope: CoroutineScope? = null
    private var webSocket: WebSocket? = null

    @Volatile
    private var shouldRun = false

    fun start() {
        val baseUrl = AppConfig.getRelayBaseUrl(context)
        if (baseUrl.isBlank()) {
            _state.value = "Non configuré (local uniquement)"
            return
        }
        stop()
        shouldRun = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        connectInternal()
    }

    fun stop() {
        shouldRun = false
        try {
            webSocket?.close(1000, "Stopped by user")
        } catch (_: Throwable) {
        }
        webSocket = null
        scope?.cancel()
        scope = null
        val baseUrl = AppConfig.getRelayBaseUrl(context)
        _state.value = if (baseUrl.isBlank()) {
            "Non configuré (local uniquement)"
        } else {
            "Hors ligne (appuie sur Exécuter)"
        }
    }

    private fun connectInternal() {
        if (!shouldRun) return
        val baseUrl = AppConfig.getRelayBaseUrl(context)
        if (baseUrl.isBlank()) {
            _state.value = "Non configuré (local uniquement)"
            return
        }
        val token = AppConfig.getToken(context)
        val wsBase = when {
            baseUrl.startsWith("https://") -> "wss://" + baseUrl.removePrefix("https://")
            baseUrl.startsWith("http://") -> "ws://" + baseUrl.removePrefix("http://")
            else -> "wss://$baseUrl"
        }.trimEnd('/')

        val wsUrl = "$wsBase/ws?token=$token"
        _state.value = "Connexion au relais..."

        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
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
                if (webSocket === ws) webSocket = null
                scheduleReconnect("Déconnecté")
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) webSocket = null
                AppLogs.log("Relais MCP erreur: ${t.message}")
                scheduleReconnect("Reconnexion au relais...")
            }
        })
    }

    private suspend fun handleIncomingFrame(ws: WebSocket, text: String) {
        val json = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return
        }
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
    }

    private fun scheduleReconnect(label: String) {
        if (!shouldRun) {
            _state.value = "Hors ligne"
            return
        }
        _state.value = label
        scope?.launch {
            delay(3000)
            if (shouldRun) {
                connectInternal()
            }
        }
    }

    companion object {
        private val _state = MutableStateFlow("Hors ligne")
        val state: StateFlow<String> = _state.asStateFlow()
    }
}
