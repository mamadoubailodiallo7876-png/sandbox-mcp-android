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
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sandboxmcp.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var drawerAdapter: DrawerAppAdapter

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
        setupAppDrawer()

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

        binding.btnAddApps.setOnClickListener {
            showAppPickerDialog()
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
        reloadAppDrawer()
    }

    private fun setupAppDrawer() {
        drawerAdapter = DrawerAppAdapter(
            onClick = { app -> launchAppInSandbox(app) },
            onLongClick = { app, anchor -> showDrawerItemMenu(app, anchor) }
        )
        binding.rvAppDrawer.layoutManager = GridLayoutManager(this, 4)
        binding.rvAppDrawer.adapter = drawerAdapter
        reloadAppDrawer()
    }

    private fun reloadAppDrawer() {
        val pinned = AppConfig.getPinnedApps(this)
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) {
                val pm = packageManager
                pinned.mapNotNull { pkg ->
                    try {
                        val ai = pm.getApplicationInfo(pkg, 0)
                        InstalledAppItem(
                            packageName = pkg,
                            label = pm.getApplicationLabel(ai).toString(),
                            icon = pm.getApplicationIcon(ai)
                        )
                    } catch (_: Throwable) {
                        null
                    }
                }.sortedBy { it.label.lowercase() }
            }
            drawerAdapter.submitList(apps)
            if (apps.isEmpty()) {
                binding.tvDrawerEmpty.visibility = View.VISIBLE
                binding.rvAppDrawer.visibility = View.GONE
            } else {
                binding.tvDrawerEmpty.visibility = View.GONE
                binding.rvAppDrawer.visibility = View.VISIBLE
            }
        }
    }

    private fun showAppPickerDialog() {
        lifecycleScope.launch {
            val allApps = withContext(Dispatchers.IO) {
                val pm = packageManager
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                pm.queryIntentActivities(intent, 0)
                    .filter { it.activityInfo.packageName != packageName }
                    .distinctBy { it.activityInfo.packageName }
                    .map {
                        InstalledAppItem(
                            packageName = it.activityInfo.packageName,
                            label = it.loadLabel(pm).toString(),
                            icon = it.loadIcon(pm)
                        )
                    }
                    .sortedBy { it.label.lowercase() }
            }

            val dialogView = LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.dialog_app_picker, null)
            val etSearch = dialogView.findViewById<EditText>(R.id.etSearchApps)
            val rvPicker = dialogView.findViewById<RecyclerView>(R.id.rvPickerApps)

            val adapter = PickerAppAdapter(allApps, AppConfig.getPinnedApps(this@MainActivity))
            rvPicker.layoutManager = LinearLayoutManager(this@MainActivity)
            rvPicker.adapter = adapter

            etSearch.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    adapter.filter(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })

            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Ajouter des applications")
                .setView(dialogView)
                .setPositiveButton("Enregistrer") { _, _ ->
                    val selected = adapter.getSelectedPackages()
                    AppConfig.setPinnedApps(this@MainActivity, selected)
                    AppLogs.log("Tiroir mis à jour (${selected.size} app(s))")
                    reloadAppDrawer()
                }
                .setNegativeButton("Annuler", null)
                .show()
        }
    }

    private fun showDrawerItemMenu(app: InstalledAppItem, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Lancer dans l'écran caché")
        popup.menu.add(0, 2, 1, "Arrêter (force-stop)")
        popup.menu.add(0, 3, 2, "Retirer du tiroir")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> launchAppInSandbox(app)
                2 -> stopAppInSandbox(app)
                3 -> {
                    AppConfig.removePinnedApp(this, app.packageName)
                    AppLogs.log("Retiré du tiroir : ${app.label}")
                    reloadAppDrawer()
                }
            }
            true
        }
        popup.show()
    }

    private fun launchAppInSandbox(app: InstalledAppItem) {
        if (!SandboxService.isRunning.value || SandboxDisplayManager.displayId.value < 0) {
            Toast.makeText(this, "Démarre d'abord le serveur MCP & écran virtuel.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ShizukuBridge.status.value.serviceBound) {
            Toast.makeText(this, "Connecte d'abord Shizuku.", Toast.LENGTH_SHORT).show()
            return
        }
        val displayId = SandboxDisplayManager.displayId.value
        lifecycleScope.launch {
            AppLogs.log("Lancement : ${app.label} → displayId=$displayId")
            val res = ShizukuBridge.launchApp(app.packageName, displayId)
            if (res.exitCode == 0) {
                Toast.makeText(this@MainActivity, "${app.label} lancé en arrière-plan", Toast.LENGTH_SHORT).show()
                delay(600)
                refreshPreviewOnce()
            } else {
                val err = res.stderr.ifBlank { res.stdout }.trim()
                AppLogs.log("Erreur lancement ${app.label}: $err")
                Toast.makeText(this@MainActivity, "Échec: $err", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stopAppInSandbox(app: InstalledAppItem) {
        if (!ShizukuBridge.status.value.serviceBound) {
            Toast.makeText(this, "Connecte d'abord Shizuku.", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val res = ShizukuBridge.stopApp(app.packageName)
            if (res.exitCode == 0) {
                AppLogs.log("Arrêtée : ${app.label}")
                Toast.makeText(this@MainActivity, "${app.label} arrêtée", Toast.LENGTH_SHORT).show()
            } else {
                val err = res.stderr.ifBlank { res.stdout }.trim()
                AppLogs.log("Erreur arrêt ${app.label}: $err")
            }
        }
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

    private fun refreshPreviewOnce() {
        val bmp = SandboxDisplayManager.getLatestBitmapCopy()
        if (bmp != null) {
            binding.ivPreview.setImageBitmap(bmp)
        }
    }

    private fun startPreviewLoop() {
        lifecycleScope.launch {
            while (isActive) {
                if (SandboxService.isRunning.value) {
                    refreshPreviewOnce()
                }
                delay(1000)
            }
        }
    }
}
