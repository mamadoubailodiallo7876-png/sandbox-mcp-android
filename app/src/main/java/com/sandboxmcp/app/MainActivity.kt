package com.sandboxmcp.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sandboxmcp.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {

    private enum class Tab { APPS, SCREEN, SETTINGS }

    private lateinit var binding: ActivityMainBinding
    private lateinit var drawerAdapter: DrawerAppAdapter

    private var currentTab: Tab = Tab.APPS
    private var isFullscreen: Boolean = false
    private var activeApp: InstalledAppItem? = null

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
        setupTabsAndNavigation()
        setupInteractiveScreen()
        setupSettingsActions()
        setupBackNavigation()

        updateCommandText()
        observeState()
        startPreviewLoop()
        selectTab(Tab.APPS)
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.refreshStatus()
        updateNotificationStatus()
        reloadAppDrawer()
    }

    private fun setupTabsAndNavigation() {
        binding.btnTabApps.setOnClickListener { selectTab(Tab.APPS) }
        binding.btnTabScreen.setOnClickListener { selectTab(Tab.SCREEN) }
        binding.btnTabSettings.setOnClickListener { selectTab(Tab.SETTINGS) }

        binding.btnQuickToggle.setOnClickListener { toggleService() }
        binding.btnAddApps.setOnClickListener { showAppPickerDialog() }
        binding.btnEmptyAddApps.setOnClickListener { showAppPickerDialog() }
        binding.btnGoToApps.setOnClickListener { selectTab(Tab.APPS) }

        binding.btnSetupAction.setOnClickListener {
            if (!ShizukuBridge.status.value.serviceBound) {
                ShizukuBridge.requestPermission()
            } else if (!SandboxService.isRunning.value) {
                SandboxService.start(this)
            }
        }
    }

    private fun setupSettingsActions() {
        binding.btnShizuku.setOnClickListener {
            ShizukuBridge.requestPermission()
        }

        binding.btnToggleService.setOnClickListener {
            toggleService()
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
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    currentTab == Tab.SCREEN && isFullscreen -> setFullscreen(false)
                    currentTab != Tab.APPS -> selectTab(Tab.APPS)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun selectTab(tab: Tab) {
        currentTab = tab
        if (tab != Tab.SCREEN && isFullscreen) {
            setFullscreen(false)
        }
        binding.tabApps.visibility = if (tab == Tab.APPS) View.VISIBLE else View.GONE
        binding.tabScreen.visibility = if (tab == Tab.SCREEN) View.VISIBLE else View.GONE
        binding.tabSettings.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.GONE

        styleTabButton(binding.btnTabApps, tab == Tab.APPS)
        styleTabButton(binding.btnTabScreen, tab == Tab.SCREEN)
        styleTabButton(binding.btnTabSettings, tab == Tab.SETTINGS)

        if (tab == Tab.SCREEN) {
            refreshPreviewOnce()
        }
    }

    private fun styleTabButton(button: MaterialButton, selected: Boolean) {
        if (selected) {
            button.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#2563EB"))
            button.setTextColor(Color.WHITE)
        } else {
            button.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            button.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    private fun setFullscreen(enabled: Boolean) {
        isFullscreen = enabled
        val barVisibility = if (enabled) View.GONE else View.VISIBLE
        binding.screenTopBar.visibility = barVisibility
        binding.bottomNavBar.visibility = barVisibility
        binding.bottomNavDivider.visibility = barVisibility
        binding.btnExitFullscreen.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupInteractiveScreen() {
        binding.btnFullscreen.setOnClickListener { setFullscreen(true) }
        binding.btnExitFullscreen.setOnClickListener { setFullscreen(false) }

        binding.btnStopActiveApp.setOnClickListener {
            val app = activeApp ?: return@setOnClickListener
            stopAppInSandbox(app)
        }

        binding.btnKeyBack.setOnClickListener { sendVirtualKey("back") }
        binding.btnKeyHome.setOnClickListener { sendVirtualKey("home") }
        binding.btnKeyRecents.setOnClickListener { sendVirtualKey("recents") }
        binding.btnTypeText.setOnClickListener { showTypeTextDialog() }

        var downX = 0f
        var downY = 0f
        var downTime = 0L

        binding.ivPreview.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = event.eventTime
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val upX = event.x
                    val upY = event.y
                    val elapsed = (event.eventTime - downTime).toInt().coerceIn(120, 800)
                    handleScreenTouch(downX, downY, upX, upY, elapsed)
                    true
                }
                else -> false
            }
        }
    }

    private fun handleScreenTouch(downX: Float, downY: Float, upX: Float, upY: Float, durationMs: Int) {
        val displayId = SandboxDisplayManager.displayId.value
        if (!SandboxService.isRunning.value || displayId < 0 || !ShizukuBridge.status.value.serviceBound) {
            return
        }
        val start = mapViewToDisplay(downX, downY) ?: return
        val end = mapViewToDisplay(upX, upY) ?: start
        val distance = hypot((upX - downX).toDouble(), (upY - downY).toDouble())

        lifecycleScope.launch {
            if (distance < 24.0) {
                ShizukuBridge.tap(start.first, start.second, displayId)
            } else {
                ShizukuBridge.swipe(start.first, start.second, end.first, end.second, durationMs, displayId)
            }
            delay(180)
            refreshPreviewOnce()
        }
    }

    private fun mapViewToDisplay(viewX: Float, viewY: Float): Pair<Int, Int>? {
        val drawable = binding.ivPreview.drawable ?: return null
        val dw = drawable.intrinsicWidth.toFloat()
        val dh = drawable.intrinsicHeight.toFloat()
        val vw = binding.ivPreview.width.toFloat()
        val vh = binding.ivPreview.height.toFloat()
        if (dw <= 0f || dh <= 0f || vw <= 0f || vh <= 0f) return null

        val scale = minOf(vw / dw, vh / dh)
        val renderedW = dw * scale
        val renderedH = dh * scale
        val offsetX = (vw - renderedW) / 2f
        val offsetY = (vh - renderedH) / 2f

        val relX = (viewX - offsetX) / renderedW
        val relY = (viewY - offsetY) / renderedH
        if (relX < 0f || relX > 1f || relY < 0f || relY > 1f) return null

        val displayW = AppConfig.getDisplayWidth(this)
        val displayH = AppConfig.getDisplayHeight(this)
        val x = (relX * displayW).toInt().coerceIn(0, displayW - 1)
        val y = (relY * displayH).toInt().coerceIn(0, displayH - 1)
        return x to y
    }

    private fun sendVirtualKey(key: String) {
        val displayId = SandboxDisplayManager.displayId.value
        if (!SandboxService.isRunning.value || displayId < 0) {
            Toast.makeText(this, "Démarre d'abord l'écran virtuel.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ShizukuBridge.status.value.serviceBound) {
            Toast.makeText(this, "Connecte d'abord Shizuku.", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            ShizukuBridge.pressKey(key, displayId)
            delay(200)
            refreshPreviewOnce()
        }
    }

    private fun showTypeTextDialog() {
        val displayId = SandboxDisplayManager.displayId.value
        if (!SandboxService.isRunning.value || displayId < 0 || !ShizukuBridge.status.value.serviceBound) {
            Toast.makeText(this, "Connecte Shizuku et démarre l'écran virtuel d'abord.", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = "Texte à saisir dans l'application..."
            setPadding(48, 32, 48, 32)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Saisir du texte")
            .setView(input)
            .setPositiveButton("Envoyer") { _, _ ->
                val text = input.text?.toString().orEmpty()
                if (text.isNotEmpty()) {
                    lifecycleScope.launch {
                        ShizukuBridge.typeText(text, displayId)
                        delay(200)
                        refreshPreviewOnce()
                    }
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun toggleService() {
        if (SandboxService.isRunning.value) {
            SandboxService.stop(this)
        } else {
            SandboxService.start(this)
        }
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
                binding.layoutDrawerEmpty.visibility = View.VISIBLE
                binding.rvAppDrawer.visibility = View.GONE
            } else {
                binding.layoutDrawerEmpty.visibility = View.GONE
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
        popup.menu.add(0, 1, 0, "Ouvrir")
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
        if (!ShizukuBridge.status.value.serviceBound) {
            Toast.makeText(this, "Connecte d'abord Shizuku.", Toast.LENGTH_SHORT).show()
            selectTab(Tab.SETTINGS)
            return
        }
        lifecycleScope.launch {
            if (!SandboxService.isRunning.value || SandboxDisplayManager.displayId.value < 0) {
                SandboxService.start(this@MainActivity)
                var waited = 0
                while (SandboxDisplayManager.displayId.value < 0 && waited < 2000) {
                    delay(100)
                    waited += 100
                }
            }
            val displayId = SandboxDisplayManager.displayId.value
            if (displayId < 0) {
                Toast.makeText(this@MainActivity, "Impossible de démarrer l'écran virtuel.", Toast.LENGTH_SHORT).show()
                return@launch
            }
            AppLogs.log("Lancement : ${app.label} → displayId=$displayId")
            val res = ShizukuBridge.launchApp(app.packageName, displayId)
            if (res.exitCode == 0) {
                activeApp = app
                binding.tvActiveAppTitle.text = app.label
                binding.btnStopActiveApp.visibility = View.VISIBLE
                selectTab(Tab.SCREEN)
                delay(450)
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
                if (activeApp?.packageName == app.packageName) {
                    activeApp = null
                    binding.tvActiveAppTitle.text = "Écran virtuel"
                    binding.btnStopActiveApp.visibility = View.GONE
                }
                delay(250)
                refreshPreviewOnce()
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
            combine(
                ShizukuBridge.status,
                SandboxService.isRunning,
                SandboxDisplayManager.displayId
            ) { shizuku, running, displayId ->
                Triple(shizuku, running, displayId)
            }.collect { (shizuku, running, displayId) ->
                binding.tvShizukuStatus.text = shizuku.detail
                binding.btnShizuku.isEnabled = !shizuku.serviceBound
                binding.btnShizuku.text = when {
                    shizuku.serviceBound -> "Shizuku connecté"
                    shizuku.permissionGranted -> "Reconnecter ShellService"
                    else -> "Autoriser / Connecter Shizuku"
                }

                if (running) {
                    binding.tvServiceStatus.text =
                        "Actif • ${AppConfig.getMcpUrl(this@MainActivity)} • displayId=$displayId"
                    binding.btnToggleService.text = "Arrêter"
                    binding.btnQuickToggle.text = "Arrêter"
                    binding.tvHeaderStatus.text = "● Actif • displayId=$displayId"
                    binding.tvHeaderStatus.setTextColor(Color.parseColor("#4ADE80"))
                } else {
                    binding.tvServiceStatus.text = "Arrêté"
                    binding.btnToggleService.text = "Démarrer"
                    binding.btnQuickToggle.text = "Démarrer"
                    binding.tvHeaderStatus.text = if (shizuku.serviceBound) {
                        "○ Prêt (écran arrêté)"
                    } else {
                        "○ Shizuku non connecté"
                    }
                    binding.tvHeaderStatus.setTextColor(Color.parseColor("#94A3B8"))
                    binding.ivPreview.setImageDrawable(null)
                    binding.layoutScreenEmpty.visibility = View.VISIBLE
                }

                when {
                    !shizuku.serviceBound -> {
                        binding.cardSetupBanner.visibility = View.VISIBLE
                        binding.tvSetupBanner.text = shizuku.detail
                        binding.btnSetupAction.text = "Connecter"
                    }
                    !running -> {
                        binding.cardSetupBanner.visibility = View.VISIBLE
                        binding.tvSetupBanner.text = "Écran virtuel arrêté — démarre-le pour afficher tes apps."
                        binding.btnSetupAction.text = "Démarrer"
                    }
                    else -> {
                        binding.cardSetupBanner.visibility = View.GONE
                    }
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
        if (!SandboxService.isRunning.value) {
            binding.layoutScreenEmpty.visibility = View.VISIBLE
            return
        }
        val bmp = SandboxDisplayManager.getLatestBitmapCopy()
        if (bmp != null) {
            binding.ivPreview.setImageBitmap(bmp)
            binding.layoutScreenEmpty.visibility = View.GONE
        }
    }

    private fun startPreviewLoop() {
        lifecycleScope.launch {
            while (isActive) {
                if (SandboxService.isRunning.value && currentTab == Tab.SCREEN) {
                    refreshPreviewOnce()
                    delay(200)
                } else {
                    delay(800)
                }
            }
        }
    }
}
