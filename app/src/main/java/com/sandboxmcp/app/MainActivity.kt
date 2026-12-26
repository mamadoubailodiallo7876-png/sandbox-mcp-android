package com.sandboxmcp.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sandboxmcp.app.databinding.ActivityMainBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val requestNotifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            // Foreground service still runs even if user denies notification display.
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ShizukuBridge.init(applicationContext)
        maybeRequestPostNotifications()

        binding.btnShizuku.setOnClickListener {
            ShizukuBridge.requestPermission()
        }

        binding.btnToggleService.setOnClickListener {
            if (SandboxService.isRunning.value) {
                SandboxService.stop(this)
            } else {
                SandboxService.start(this)
            }
        }

        binding.btnNotifAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.btnCopyCommand.setOnClickListener {
            val cmd = AppConfig.getClaudeCodeCommand(this)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Claude Code MCP Command", cmd))
            Toast.makeText(this, "Commande copiée !", Toast.LENGTH_SHORT).show()
        }

        binding.btnRegenToken.setOnClickListener {
            AppConfig.regenerateToken(this)
            updateCommandText()
            AppLogs.log("Token MCP régénéré")
            Toast.makeText(this, "Nouveau token généré", Toast.LENGTH_SHORT).show()
        }

        updateCommandText()
        observeState()
        startPreviewLoop()
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.refreshStatus()
        updateNotificationStatus()
    }

    private fun maybeRequestPostNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun updateCommandText() {
        binding.tvClaudeCommand.text = AppConfig.getClaudeCodeCommand(this)
    }

    private fun updateNotificationStatus() {
        val connected = SandboxNotificationListener.isConnected
        binding.tvNotifStatus.text = if (connected) {
            "Accès notifications : actif (lecture & réponse en arrière-plan)"
        } else {
            "Accès notifications : désactivé (optionnel pour list/reply_notification)"
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            ShizukuBridge.status.collect { status ->
                binding.tvShizukuStatus.text = status.detail
                binding.btnShizuku.isEnabled = !status.serviceBound
                binding.btnShizuku.text = when {
                    status.serviceBound -> "Shizuku connecté"
                    status.permissionGranted -> "Reconnecter ShellService"
                    else -> "Autoriser / Connecter Shizuku"
                }
            }
        }

        lifecycleScope.launch {
            combine(SandboxService.isRunning, SandboxDisplayManager.displayId) { running, displayId ->
                running to displayId
            }.collect { (running, displayId) ->
                if (running) {
                    binding.tvServiceStatus.text =
                        "Actif • ${AppConfig.getMcpUrl(this@MainActivity)} • displayId=$displayId"
                    binding.btnToggleService.text = "Arrêter"
                } else {
                    binding.tvServiceStatus.text = "Arrêté"
                    binding.btnToggleService.text = "Démarrer"
                }
            }
        }

        lifecycleScope.launch {
            AppLogs.lines.collect { lines ->
                binding.tvLogs.text = if (lines.isEmpty()) {
                    "Aucune activité pour l'instant."
                } else {
                    lines.joinToString("\n")
                }
            }
        }
    }

    private fun startPreviewLoop() {
        lifecycleScope.launch {
            while (isActive) {
                if (SandboxService.isRunning.value) {
                    val bmp = SandboxDisplayManager.getLatestBitmapCopy()
                    if (bmp != null) {
                        binding.ivPreview.setImageBitmap(bmp)
                    }
                }
                delay(1000)
            }
        }
    }
}
