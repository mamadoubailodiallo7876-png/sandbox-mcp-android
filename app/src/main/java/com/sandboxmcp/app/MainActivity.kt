package com.sandboxmcp.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {

    private enum class Screen { HOME, DISPLAY, SETTINGS }

    private lateinit var binding: ActivityMainBinding
    private lateinit var drawerAdapter: DrawerAppAdapter

    private var currentScreen: Screen = Screen.HOME
    private var lastRenderedVersion: Long = -1L
    private var isAppPickerOpen: Boolean = false
    private var isLaunchingApp: Boolean = false
    private var isUpdatingApp: Boolean = false
    private var activePackageName: String? = null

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
        setupNavigation()
        setupInteractiveScreen()
        setupSettingsActions()
        setupBackNavigation()

        updateCommandText()
        observeState()
        startPreviewLoop()
        showScreen(Screen.HOME)

        if (intent?.getBooleanExtra("auto_start", false) == true) {
            intent.removeExtra("auto_start")
            if (!SandboxService.isRunning.value) {
                SandboxService.start(this)
                AppLogs.log("Redémarrage automatique du serveur MCP après mise à jour")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.refreshStatus()
        if (ShizukuBridge.hasPermission() && !ShizukuBridge.status.value.serviceBound) {
            ShizukuBridge.bindShellService()
        }
        updateNotificationStatus()
        reloadAppDrawer()
        applyImmersiveMode(currentScreen == Screen.DISPLAY)
        SandboxDisplayManager.isPreviewActive = (currentScreen == Screen.DISPLAY && !isLaunchingApp)
    }

    override fun onPause() {
        super.onPause()
        SandboxDisplayManager.isPreviewActive = false
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (currentScreen == Screen.DISPLAY && !isChangingConfigurations && !isLaunchingApp) {
            showScreen(Screen.HOME)
        }
    }

    override fun onStop() {
        super.onStop()
        if (currentScreen == Screen.DISPLAY && !isChangingConfigurations && !isLaunchingApp) {
            showScreen(Screen.HOME)
        }
    }

    private fun setupNavigation() {
        binding.btnAddApps.setOnClickListener { showAppPickerDialog()  }
        binding.btnLaunchModeToggle.setOnClickListener { toggleLaunchMode() }
        updateLaunchModeButton()
        binding.btnQuickToggle.setOnClickListener { toggleService() }
        binding.btnOpenSettings.setOnClickListener {
            showScreen(Screen.SETTINGS)
        }
        binding.btnCloseSettings.setOnClickListener { showScreen(Screen.HOME) }
        binding.btnGoToApps.setOnClickListener { showScreen(Screen.HOME) }
        binding.btnEmptyAddApps.setOnClickListener { showAppPickerDialog() }

        binding.btnSetupAction.setOnClickListener {
            if (!ShizukuBridge.status.value.serviceBound) {
                ShizukuBridge.requestPermission()
            } else if (!SandboxService.isRunning.value) {
                SandboxService.start(this)
            }
        }
    }

    private fun setupSettingsActions() {
        binding.etRelayUrl.setText(AppConfig.getRelayBaseUrl(this))

        binding.btnSaveRelay.setOnClickListener {
            val rawUrl = binding.etRelayUrl.text?.toString().orEmpty()
            AppConfig.setRelayBaseUrl(this, rawUrl)
                .onSuccess { normalized ->
                    binding.etRelayUrl.setText(normalized)
                    updateCommandText()
                    SandboxService.reconnectRelay(this)
                    val msg = if (normalized.isEmpty()) {
                        "Relais désactivé"
                    } else {
                        "URL relais enregistrée"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    Toast.makeText(
                        this,
                        "URL invalide : utilise https://... (ou vide pour désactiver)",
                        Toast.LENGTH_LONG
                    ).show()
                }
        }

        binding.btnCopyPublicUrl.setOnClickListener {
            val publicUrl = AppConfig.getPublicMcpUrl(this)
            if (publicUrl.isBlank()) {
                Toast.makeText(this, "Configure d'abord l'URL du relais", Toast.LENGTH_SHORT).show()
            } else {
                copySensitiveText("Online MCP URL", publicUrl, "URL MCP en ligne copiée !")
            }
        }

        binding.btnShizuku.setOnClickListener {
            ShizukuBridge.requestPermission()
        }


        binding.btnToggleService.setOnClickListener {
            toggleService()
        }

        binding.btnNotifAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.btnRegenToken.setOnClickListener {
            AppConfig.regenerateToken(this)
            updateCommandText()
            SandboxService.reconnectRelay(this)
            AppLogs.log("Token MCP régénéré")
            Toast.makeText(this, "Nouveau token généré", Toast.LENGTH_SHORT).show()
        }

        binding.btnAutoUpdate.setOnClickListener {
            startAutoUpdate()
        }

        binding.switchSandboxMute.isChecked = AppConfig.isSandboxAudioMicMuted(this)
        binding.switchSandboxMute.setOnCheckedChangeListener { _, isChecked ->
            AppConfig.setSandboxAudioMicMuted(this, isChecked)
            if (!ShizukuBridge.isShellBound()) {
                val msg = if (isChecked) {
                    "Activé : sera appliqué au sandbox dès que Shizuku sera connecté"
                } else {
                    "Désactivé : sera appliqué dès que Shizuku sera connecté"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            binding.switchSandboxMute.isEnabled = false
            lifecycleScope.launch {
                val (count, err) = withContext(Dispatchers.IO) {
                    ShizukuBridge.applySandboxAudioMicPolicyAll(isChecked)
                }
                binding.switchSandboxMute.isEnabled = true
                val msg = when {
                    err != null -> "Erreur son/micro sandbox : $err"
                    isChecked -> "Son & micro coupés dans le sandbox ($count app(s))"
                    else -> "Son & micro réactivés dans le sandbox ($count app(s))"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        binding.switchSandboxCamera.isChecked = AppConfig.isSandboxCameraDisabled(this)
        binding.switchSandboxCamera.setOnCheckedChangeListener { _, isChecked ->
            AppConfig.setSandboxCameraDisabled(this, isChecked)
            if (!ShizukuBridge.isShellBound()) {
                val msg = if (isChecked) {
                    "Activé : caméras bloquées dans le sandbox dès que Shizuku sera connecté"
                } else {
                    "Désactivé : sera appliqué dès que Shizuku sera connecté"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            binding.switchSandboxCamera.isEnabled = false
            lifecycleScope.launch {
                val (count, err) = withContext(Dispatchers.IO) {
                    ShizukuBridge.applySandboxCameraPolicyAll(isChecked)
                }
                binding.switchSandboxCamera.isEnabled = true
                val msg = when {
                    err != null -> "Erreur caméras sandbox : $err"
                    isChecked -> "Caméras désactivées dans le sandbox ($count app(s))"
                    else -> "Caméras réactivées dans le sandbox ($count app(s))"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startAutoUpdate() {
        if (isUpdatingApp) return
        isUpdatingApp = true
        binding.btnAutoUpdate.isEnabled = false
        binding.btnAutoUpdate.text = "Téléchargement..."

        lifecycleScope.launch {
            try {
                val result = AppUpdater.downloadAndInstall(this@MainActivity) { status ->
                    withContext(Dispatchers.Main) {
                        binding.btnAutoUpdate.text = status
                    }
                }
                result.onSuccess { msg ->
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    AppLogs.log("Erreur mise à jour : ${err.message}")
                    Toast.makeText(
                        this@MainActivity,
                        "Échec MAJ : ${err.message ?: "Erreur réseau"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                isUpdatingApp = false
                binding.btnAutoUpdate.isEnabled = true
                binding.btnAutoUpdate.text = "Mettre à jour"
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentScreen != Screen.HOME) {
                    showScreen(Screen.HOME)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun showScreen(screen: Screen) {
        val leavingDisplay = (currentScreen == Screen.DISPLAY && screen != Screen.DISPLAY)
        currentScreen = screen
        binding.viewHome.visibility = if (screen == Screen.HOME) View.VISIBLE else View.GONE
        binding.viewScreen.visibility = if (screen == Screen.DISPLAY) View.VISIBLE else View.GONE
        binding.viewSettings.visibility = if (screen == Screen.SETTINGS) View.VISIBLE else View.GONE

        val isDisplay = (screen == Screen.DISPLAY)
        applyImmersiveMode(isDisplay)
        SandboxDisplayManager.isPreviewActive = (isDisplay && !isLaunchingApp)

        if (leavingDisplay) {
            lastRenderedVersion = -1L
            binding.ivPreview.setImageDrawable(null)
            SandboxDisplayManager.clearLatestFrame()
            val pkgToStop = activePackageName
            activePackageName = null
            if (!pkgToStop.isNullOrBlank() &&
                ShizukuBridge.status.value.serviceBound &&
                !McpServer.isPackageManagedByMcp(pkgToStop)
            ) {
                kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    ShizukuBridge.stopApp(pkgToStop)
                }
            }
            if (screen == Screen.HOME) {
                reloadAppDrawer()
            }
        }

        if (isDisplay && !isLaunchingApp) {
            SandboxDisplayManager.requestImmediateFrame()
            lifecycleScope.launch { refreshPreviewIfChanged(force = true) }
        }
    }

    private fun applyImmersiveMode(immersive: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !immersive)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        if (immersive) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupInteractiveScreen() {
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
            SandboxDisplayManager.requestImmediateFrame()
            delay(140)
            refreshPreviewIfChanged()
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

    private fun isInstalledOnHost(packageName: String): Boolean {
        return try {
            packageManager.getApplicationInfo(packageName, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private var drawerLoadJob: kotlinx.coroutines.Job? = null

    private fun renderDrawerApps(apps: List<InstalledAppItem>) {
        drawerAdapter.submitList(apps)
        if (apps.isEmpty()) {
            binding.layoutDrawerEmpty.visibility = View.VISIBLE
            binding.rvAppDrawer.visibility = View.GONE
        } else {
            binding.layoutDrawerEmpty.visibility = View.GONE
            binding.rvAppDrawer.visibility = View.VISIBLE
        }
    }

    private fun reloadAppDrawer() {
        drawerLoadJob?.cancel()
        drawerLoadJob = lifecycleScope.launch {
            val currentPinned = AppConfig.getPinnedApps(this@MainActivity).toMutableSet()

            // Phase 1: Instant load from memory cache & host PackageManager (zero shell commands)
            val fastApps = withContext(Dispatchers.IO) {
                currentPinned.mapNotNull { pkg ->
                    ShizukuBridge.getCachedAppItem(pkg)
                        ?: ShizukuBridge.loadAppItemForPackage(this@MainActivity, pkg, -1)
                }.sortedBy { it.label.lowercase() }
            }
            renderDrawerApps(fastApps)

            // Phase 2: Background sync for sandbox-only apps in a single shell command
            if (!AppConfig.isIsolationEnabled(this@MainActivity) || !ShizukuBridge.isShellBound()) {
                return@launch
            }
            val updatedApps = withContext(Dispatchers.IO) {
                val sandboxUid = ShizukuBridge.resolveExistingSandboxUserId()
                if (sandboxUid <= 0) return@withContext null

                val hiddenSandbox = AppConfig.getHiddenSandboxApps(this@MainActivity)
                val sandboxApkMap = ShizukuBridge.listSandboxThirdPartyPackagesWithPaths(sandboxUid)

                val newlyDetected = sandboxApkMap.keys.filter { pkg ->
                    pkg !in currentPinned && pkg !in hiddenSandbox && !isInstalledOnHost(pkg)
                }
                if (newlyDetected.isNotEmpty()) {
                    currentPinned.addAll(newlyDetected)
                    AppConfig.setPinnedApps(this@MainActivity, currentPinned)
                    AppLogs.log("${newlyDetected.size} app(s) Play Store sandbox ajoutée(s) au tiroir")
                }

                val missingFromFast = currentPinned.any { pkg -> fastApps.none { it.packageName == pkg } }
                if (newlyDetected.isEmpty() && !missingFromFast) {
                    return@withContext null
                }

                currentPinned.mapNotNull { pkg ->
                    ShizukuBridge.loadAppItemForPackage(
                        this@MainActivity,
                        pkg,
                        sandboxUid,
                        preloadedApkPath = sandboxApkMap[pkg]
                    )
                }.sortedBy { it.label.lowercase() }
            }
            if (updatedApps != null) {
                renderDrawerApps(updatedApps)
            }
        }
    }

    private fun showAppPickerDialog() {
        if (isAppPickerOpen) return
        isAppPickerOpen = true

        lifecycleScope.launch {
            val allApps = withContext(Dispatchers.IO) {
                val pm = packageManager
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val byPackage = linkedMapOf<String, InstalledAppItem>()
                pm.queryIntentActivities(intent, 0)
                    .filter { it.activityInfo.packageName != packageName }
                    .forEach {
                        val pkg = it.activityInfo.packageName
                        if (!byPackage.containsKey(pkg)) {
                            val cached = ShizukuBridge.getCachedAppItem(pkg)
                            byPackage[pkg] = cached ?: InstalledAppItem(
                                packageName = pkg,
                                label = it.loadLabel(pm).toString(),
                                icon = it.loadIcon(pm)
                            )
                        }
                    }

                if (AppConfig.isIsolationEnabled(this@MainActivity) && ShizukuBridge.isShellBound()) {
                    val sandboxUid = ShizukuBridge.resolveExistingSandboxUserId()
                    if (sandboxUid > 0) {
                        val sandboxApkMap = ShizukuBridge.listSandboxThirdPartyPackagesWithPaths(sandboxUid)
                        for ((pkg, apkPath) in sandboxApkMap) {
                            if (!byPackage.containsKey(pkg)) {
                                val item = ShizukuBridge.loadAppItemForPackage(
                                    this@MainActivity,
                                    pkg,
                                    sandboxUid,
                                    preloadedApkPath = apkPath
                                )
                                if (item != null) {
                                    byPackage[pkg] = item
                                }
                            }
                        }
                    }
                }

                byPackage.values.sortedBy { it.label.lowercase() }
            }

            if (isFinishing || isDestroyed) {
                isAppPickerOpen = false
                return@launch
            }

            val dialogView = LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.dialog_app_picker, null)
            val etSearch = dialogView.findViewById<EditText>(R.id.etSearchApps)
            val rvPicker = dialogView.findViewById<RecyclerView>(R.id.rvPickerApps)

            val previous = AppConfig.getPinnedApps(this@MainActivity)
            val adapter = PickerAppAdapter(allApps, previous)
            rvPicker.layoutManager = LinearLayoutManager(this@MainActivity)
            rvPicker.adapter = adapter

            etSearch.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    adapter.filter(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })

            val dialog = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Importer des applications (isolées)")
                .setView(dialogView)
                .setPositiveButton("Enregistrer") { d, _ ->
                    d.dismiss()
                    val selected = adapter.getSelectedPackages()
                    val newlyAdded = selected - previous
                    val removed = previous - selected
                    val hidden = AppConfig.getHiddenSandboxApps(this@MainActivity).toMutableSet()
                    hidden.removeAll(selected)
                    hidden.addAll(removed.filter { !isInstalledOnHost(it) })
                    AppConfig.setHiddenSandboxApps(this@MainActivity, hidden)
                    AppConfig.setPinnedApps(this@MainActivity, selected)
                    AppLogs.log("Tiroir mis à jour (${selected.size} app(s))")
                    reloadAppDrawer()

                    if (newlyAdded.isNotEmpty() && ShizukuBridge.status.value.serviceBound && AppConfig.isIsolationEnabled(this@MainActivity)) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val (uid, err) = ShizukuBridge.ensureIsolatedProfile()
                            if (uid <= 0) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Profil isolé indisponible : $err",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                return@launch
                            }
                            var okCount = 0
                            for (pkg in newlyAdded) {
                                val res = ShizukuBridge.installAppInProfile(pkg, uid)
                                if (res.exitCode == 0) okCount++
                            }
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "$okCount/${newlyAdded.size} app(s) clonée(s) en compte séparé (userId=$uid)",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
                .setNegativeButton("Annuler") { d, _ -> d.dismiss() }
                .create()

            dialog.setOnDismissListener {
                isAppPickerOpen = false
            }
            dialog.show()
        }
    }

    private data class AppShortcutItem(
        val label: String,
        val action: String?,
        val targetClass: String?,
        val dataUri: String?
    )

    private fun loadStaticAppShortcuts(packageName: String): List<AppShortcutItem> {
        return try {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return emptyList()
            val component = launchIntent.component ?: return emptyList()
            val activityInfo = packageManager.getActivityInfo(component, PackageManager.GET_META_DATA)
            val resId = activityInfo.metaData?.getInt("android.app.shortcuts", 0) ?: 0
            if (resId == 0) return emptyList()

            val appResources = packageManager.getResourcesForApplication(packageName)
            val parser = appResources.getXml(resId)
            val androidNs = "http://schemas.android.com/apk/res/android"
            val shortcuts = mutableListOf<AppShortcutItem>()

            var inShortcut = false
            var shortcutEnabled = true
            var shortcutLabel = ""
            var intentAction: String? = null
            var intentTargetClass: String? = null
            var intentData: String? = null

            var eventType = parser.eventType
            while (eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT && shortcuts.size < 4) {
                when (eventType) {
                    org.xmlpull.v1.XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "shortcut" -> {
                                inShortcut = true
                                shortcutEnabled = parser.getAttributeBooleanValue(androidNs, "enabled", true)
                                val labelRes = parser.getAttributeResourceValue(androidNs, "shortcutShortLabel", 0)
                                    .takeIf { it != 0 }
                                    ?: parser.getAttributeResourceValue(androidNs, "shortcutLongLabel", 0)
                                shortcutLabel = if (labelRes != 0) {
                                    runCatching { appResources.getString(labelRes) }.getOrDefault("")
                                } else {
                                    parser.getAttributeValue(androidNs, "shortcutShortLabel").orEmpty()
                                }
                                intentAction = null
                                intentTargetClass = null
                                intentData = null
                            }
                            "intent" -> if (inShortcut && intentAction == null && intentTargetClass == null) {
                                intentAction = parser.getAttributeValue(androidNs, "action")
                                intentTargetClass = parser.getAttributeValue(androidNs, "targetClass")
                                intentData = parser.getAttributeValue(androidNs, "data")
                            }
                        }
                    }
                    org.xmlpull.v1.XmlPullParser.END_TAG -> {
                        if (parser.name == "shortcut" && inShortcut) {
                            if (shortcutEnabled && shortcutLabel.isNotBlank() &&
                                (!intentAction.isNullOrBlank() || !intentTargetClass.isNullOrBlank())
                            ) {
                                shortcuts.add(
                                    AppShortcutItem(
                                        label = shortcutLabel,
                                        action = intentAction,
                                        targetClass = intentTargetClass,
                                        dataUri = intentData
                                    )
                                )
                            }
                            inShortcut = false
                        }
                    }
                }
                eventType = parser.next()
            }
            parser.close()
            shortcuts
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun showDrawerItemMenu(app: InstalledAppItem, anchor: View) {
        if (AppConfig.isNativeLaunchMode(this)) {
            showNativeHostMenu(app, anchor)
            return
        }
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Ouvrir")
        popup.menu.add(0, 2, 1, "Arrêter (force-stop)")
        popup.menu.add(0, 3, 2, "Retirer (et supprimer ses données isolées)")
        popup.menu.add(0, 4, 3, "Ajouter / gérer les apps")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> launchAppInSandbox(app)
                2 -> stopAppInSandbox(app)
                3 -> removeAppFromDrawerAndProfile(app)
                4 -> showAppPickerDialog()
            }
            true
        }
        popup.show()
    }

    private fun showNativeHostMenu(app: InstalledAppItem, anchor: View) {
        val shortcuts = loadStaticAppShortcuts(app.packageName)
        val popup = PopupMenu(this, anchor)
        var order = 0
        shortcuts.forEachIndexed { idx, shortcut ->
            popup.menu.add(0, 100 + idx, order++, shortcut.label)
        }
        popup.menu.add(1, 10, order++, "Infos sur l'appli")
        popup.menu.add(1, 11, order++, "Notifications")
        popup.menu.add(1, 12, order++, "Forcer l'arrêt")
        popup.menu.add(1, 13, order++, "Désinstaller")
        popup.menu.add(2, 14, order, "Gérer les apps")

        popup.setOnMenuItemClickListener { item ->
            when {
                item.itemId in 100 until (100 + shortcuts.size) -> {
                    val shortcut = shortcuts[item.itemId - 100]
                    if (!ShizukuBridge.status.value.serviceBound) {
                        Toast.makeText(this, "Connecte d'abord Shizuku dans Paramètres.", Toast.LENGTH_SHORT).show()
                        showScreen(Screen.SETTINGS)
                    } else {
                        lifecycleScope.launch {
                            AppLogs.log("Raccourci natif : ${app.label} → ${shortcut.label}")
                            val res = ShizukuBridge.launchShortcutIntent(
                                packageName = app.packageName,
                                action = shortcut.action,
                                targetClass = shortcut.targetClass,
                                dataUri = shortcut.dataUri
                            )
                            if (res.exitCode != 0) {
                                val err = res.stderr.ifBlank { res.stdout }.trim()
                                Toast.makeText(this@MainActivity, "Échec: $err", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
                item.itemId == 10 -> openIsolatedAppInfo(app)
                item.itemId == 11 -> openIsolatedAppNotifications(app)
                item.itemId == 12 -> stopAppInSandbox(app)
                item.itemId == 13 -> removeAppFromDrawerAndProfile(app)
                item.itemId == 14 -> showAppPickerDialog()
            }
            true
        }
        popup.show()
    }

    private fun openIsolatedAppInfo(app: InstalledAppItem) {
        if (!ShizukuBridge.status.value.serviceBound) {
            Toast.makeText(this, "Connecte d'abord Shizuku dans Paramètres.", Toast.LENGTH_SHORT).show()
            showScreen(Screen.SETTINGS)
            return
        }
        lifecycleScope.launch {
            val res = ShizukuBridge.openAppInfo(app.packageName)
            if (res.exitCode != 0) {
                val err = res.stderr.ifBlank { res.stdout }.trim()
                AppLogs.log("Erreur Infos appli ${app.label}: $err")
                Toast.makeText(this@MainActivity, "Échec: $err", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openIsolatedAppNotifications(app: InstalledAppItem) {
        if (!ShizukuBridge.status.value.serviceBound) {
            Toast.makeText(this, "Connecte d'abord Shizuku dans Paramètres.", Toast.LENGTH_SHORT).show()
            showScreen(Screen.SETTINGS)
            return
        }
        lifecycleScope.launch {
            val res = ShizukuBridge.openAppNotificationSettings(app.packageName)
            if (res.exitCode != 0) {
                val err = res.stderr.ifBlank { res.stdout }.trim()
                AppLogs.log("Erreur Notifications ${app.label}: $err")
                Toast.makeText(this@MainActivity, "Échec: $err", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun removeAppFromDrawerAndProfile(app: InstalledAppItem) {
        AppConfig.removePinnedApp(this, app.packageName)
        McpServer.markPackageStopped(app.packageName)
        AppLogs.log("Retiré du tiroir : ${app.label}")
        reloadAppDrawer()
        val uid = AppConfig.getSandboxUserId(this)
        if (uid > 0 && ShizukuBridge.status.value.serviceBound) {
            lifecycleScope.launch {
                ShizukuBridge.uninstallAppFromProfile(app.packageName, uid)
            }
        }
    }

    private fun toggleLaunchMode() {
        val next = !AppConfig.isNativeLaunchMode(this)
        AppConfig.setNativeLaunchMode(this, next)
        updateLaunchModeButton()
        val msg = if (next) {
            "Mode Natif activé : les apps s'ouvrent sur l'écran principal"
        } else {
            "Mode Sandbox activé : les apps s'ouvrent sur l'écran virtuel"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun updateLaunchModeButton() {
        val nativeMode = AppConfig.isNativeLaunchMode(this)
        binding.btnLaunchModeToggle.text = if (nativeMode) "Natif" else "Sandbox"
    }

    private fun launchAppInSandbox(app: InstalledAppItem) {
        if (!ShizukuBridge.status.value.serviceBound) {
            Toast.makeText(this, "Connecte d'abord Shizuku dans Paramètres.", Toast.LENGTH_SHORT).show()
            showScreen(Screen.SETTINGS)
            return
        }
        if (AppConfig.isNativeLaunchMode(this)) {
            lifecycleScope.launch {
                AppLogs.log("Lancement natif : ${app.label} → displayId=0")
                val res = ShizukuBridge.launchApp(app.packageName, 0)
                if (res.exitCode != 0) {
                    val err = res.stderr.ifBlank { res.stdout }.trim()
                    AppLogs.log("Erreur lancement natif ${app.label}: $err")
                    Toast.makeText(this@MainActivity, "Échec: $err", Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        lifecycleScope.launch {
            isLaunchingApp = true
            SandboxDisplayManager.isPreviewActive = false
            try {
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

                // Clear any stale bitmap from a previously opened app before showing the display
                binding.ivPreview.setImageDrawable(null)
                binding.layoutScreenEmpty.visibility = View.GONE
                SandboxDisplayManager.clearLatestFrame()
                lastRenderedVersion = SandboxDisplayManager.frameVersion.get()

                showScreen(Screen.DISPLAY)

                // Ensure any previous non-MCP app is stopped on the virtual display before launching the new one
                val prevPkg = activePackageName
                if (!prevPkg.isNullOrBlank() &&
                    prevPkg != app.packageName &&
                    !McpServer.isPackageManagedByMcp(prevPkg)
                ) {
                    ShizukuBridge.stopApp(prevPkg)
                }

                AppLogs.log("Lancement isolé : ${app.label} → displayId=$displayId")
                val res = ShizukuBridge.launchApp(app.packageName, displayId)
                if (res.exitCode == 0) {
                    activePackageName = app.packageName
                    // Let Android draw the new app window before capturing the first frame
                    delay(300)
                    SandboxDisplayManager.clearLatestFrame()
                    lastRenderedVersion = SandboxDisplayManager.frameVersion.get()
                    SandboxDisplayManager.isPreviewActive = (currentScreen == Screen.DISPLAY)
                    SandboxDisplayManager.requestImmediateFrame()
                    delay(150)
                    refreshPreviewIfChanged()
                } else {
                    showScreen(Screen.HOME)
                    val err = res.stderr.ifBlank { res.stdout }.trim()
                    AppLogs.log("Erreur lancement ${app.label}: $err")
                    Toast.makeText(this@MainActivity, "Échec: $err", Toast.LENGTH_LONG).show()
                }
            } finally {
                isLaunchingApp = false
                if (currentScreen == Screen.DISPLAY) {
                    SandboxDisplayManager.isPreviewActive = true
                }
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
                McpServer.markPackageStopped(app.packageName)
                if (activePackageName == app.packageName) {
                    activePackageName = null
                }
                AppLogs.log("Arrêtée : ${app.label}")
                Toast.makeText(this@MainActivity, "${app.label} arrêtée", Toast.LENGTH_SHORT).show()
                delay(250)
                refreshPreviewIfChanged(force = true)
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

    private fun copySensitiveText(label: String, text: String, toastMessage: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun updateCommandText() {
        val publicUrl = AppConfig.getPublicMcpUrl(this)
        binding.tvPublicMcpUrl.text = publicUrl.ifBlank {
            "Colle l'URL HTTPS de ton relais Cloudflare Worker ci-dessus pour obtenir ton URL MCP en ligne."
        }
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
            RelayClient.state.collect { binding.tvRelayStatus.text = it }
        }

        lifecycleScope.launch {
            McpServer.activePackages.collect { activePkgs ->
                drawerAdapter.setActiveMcpPackages(activePkgs)
                val dot = binding.vSandboxMcpActiveDot
                if (activePkgs.isNotEmpty()) {
                    dot.visibility = View.VISIBLE
                    if (dot.animation == null) {
                        val blink = android.view.animation.AlphaAnimation(1.0f, 0.2f).apply {
                            duration = 550L
                            repeatMode = android.view.animation.Animation.REVERSE
                            repeatCount = android.view.animation.Animation.INFINITE
                        }
                        dot.startAnimation(blink)
                    }
                } else {
                    dot.clearAnimation()
                    dot.visibility = View.GONE
                }
            }
        }

        lifecycleScope.launch {
            var wasShizukuBound = false
            combine(
                ShizukuBridge.status,
                SandboxService.isRunning,
                SandboxDisplayManager.displayId
            ) { shizuku, running, displayId ->
                Triple(shizuku, running, displayId)
            }.collect { (shizuku, running, displayId) ->
                if (shizuku.serviceBound && !wasShizukuBound) {
                    reloadAppDrawer()
                    if (AppConfig.isSandboxAudioMicMuted(this@MainActivity)) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            ShizukuBridge.applySandboxAudioMicPolicyAll(muted = true)
                        }
                    }
                    if (AppConfig.isSandboxCameraDisabled(this@MainActivity)) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            ShizukuBridge.applySandboxCameraPolicyAll(disabled = true)
                        }
                    }
                }
                wasShizukuBound = shizuku.serviceBound
                binding.tvShizukuStatus.text = shizuku.detail
                binding.tvShizukuStatus.setTextColor(
                    Color.parseColor(if (shizuku.serviceBound) "#4ADE80" else "#94A3B8")
                )
                binding.btnShizuku.isEnabled = !shizuku.serviceBound
                binding.btnShizuku.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (shizuku.serviceBound) "#1E293B" else "#2563EB")
                )
                binding.btnShizuku.text = when {
                    shizuku.serviceBound -> "Shizuku connecté"
                    shizuku.permissionGranted -> "Reconnecter ShellService"
                    else -> "Autoriser / Connecter Shizuku"
                }

                if (running) {
                    binding.tvServiceStatus.text = "Actif • displayId=$displayId"
                    binding.tvServiceStatus.setTextColor(Color.parseColor("#4ADE80"))
                    binding.btnToggleService.text = "Arrêter"
                    binding.btnToggleService.backgroundTintList =
                        ColorStateList.valueOf(Color.parseColor("#DC2626"))
                    binding.btnQuickToggle.text = "Arrêter"
                    binding.btnQuickToggle.backgroundTintList =
                        ColorStateList.valueOf(Color.parseColor("#DC2626"))
                    binding.btnQuickToggle.setTextColor(Color.WHITE)
                } else {
                    binding.tvServiceStatus.text = "Arrêté"
                    binding.tvServiceStatus.setTextColor(Color.parseColor("#94A3B8"))
                    binding.btnToggleService.text = "Exécuter"
                    binding.btnToggleService.backgroundTintList =
                        ColorStateList.valueOf(Color.parseColor("#2563EB"))
                    binding.btnQuickToggle.text = "Exécuter"
                    binding.btnQuickToggle.backgroundTintList =
                        ColorStateList.valueOf(Color.parseColor("#2563EB"))
                    binding.btnQuickToggle.setTextColor(Color.WHITE)
                    lastRenderedVersion = -1L
                    activePackageName = null
                    binding.ivPreview.setImageDrawable(null)
                    binding.layoutScreenEmpty.visibility = View.VISIBLE
                }

                if (!shizuku.serviceBound) {
                    binding.cardSetupBanner.visibility = View.VISIBLE
                    binding.tvSetupBanner.text = shizuku.detail
                    binding.btnSetupAction.text = "Connecter"
                } else {
                    binding.cardSetupBanner.visibility = View.GONE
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

    private suspend fun refreshPreviewIfChanged(force: Boolean = false) {
        if (!SandboxService.isRunning.value) {
            binding.layoutScreenEmpty.visibility = View.VISIBLE
            return
        }
        if (isLaunchingApp) return
        val ver = SandboxDisplayManager.frameVersion.get()
        if (!force && ver == lastRenderedVersion) {
            return
        }
        val bmp = withContext(Dispatchers.Default) {
            SandboxDisplayManager.getLatestBitmapCopy()
        }
        if (bmp != null) {
            lastRenderedVersion = ver
            binding.ivPreview.setImageBitmap(bmp)
            binding.layoutScreenEmpty.visibility = View.GONE
        }
    }

    private fun startPreviewLoop() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    if (SandboxService.isRunning.value && currentScreen == Screen.DISPLAY) {
                        refreshPreviewIfChanged()
                        delay(120)
                    } else {
                        delay(1000)
                    }
                }
            }
        }
    }
}
