package com.sandboxmcp.app

import android.content.ComponentName
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.PersistableBundle
import android.util.Base64
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.util.UUID

@Serializable
data class CommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
)

@Serializable
data class AppInfo(
    val packageName: String,
    val label: String
)

data class ScreenshotResult(
    val base64: String,
    val mimeType: String,
    val width: Int,
    val height: Int
)

data class ShizukuStatus(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val detail: String = "En attente de Shizuku"
)

/**
 * Coordinates Shizuku permission, UserService binding, isolated Android profile management,
 * and privileged sandbox commands (clone app, launch app on virtual display, tap, swipe, etc.).
 */
object ShizukuBridge {
    private val clipboardLock = Mutex()
    private const val REQUEST_CODE_SHIZUKU = 1001
    private const val CHUNK_SIZE = 192 * 1024 // 192 KB raw bytes -> safe under Binder 1 MB limit
    private const val PROFILE_NAME = "SandboxMCP"

    private var appContext: Context? = null
    private var shellService: IShellService? = null

    private val _status = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
        if (hasPermission()) {
            bindShellService()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        clearProfileCaches()
        refreshStatus()
        AppLogs.log("Shizuku déconnecté")
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE_SHIZUKU) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                AppLogs.log(if (granted) "Permission Shizuku accordée" else "Permission Shizuku refusée")
                refreshStatus()
                if (granted) {
                    bindShellService()
                }
            }
        }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            shellService = IShellService.Stub.asInterface(service)
            clearProfileCaches()
            refreshStatus()
            AppLogs.log("ShellService Shizuku connecté")
            SandboxDisplayManager.upgradeToPrivilegedIfNeeded()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            clearProfileCaches()
            refreshStatus()
            AppLogs.log("ShellService Shizuku déconnecté")
        }
    }

    private var initialized = false

    fun init(context: Context) {
        appContext = context.applicationContext
        if (initialized) {
            refreshStatus()
            return
        }
        initialized = true
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        refreshStatus()
    }

    fun isShellBound(): Boolean = shellService != null

    fun createPrivilegedVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Int {
        val svc = shellService ?: return -1
        return try {
            svc.createVirtualDisplay(name, width, height, dpi, surface)
        } catch (t: Throwable) {
            AppLogs.log("Erreur createPrivilegedVirtualDisplay: ${t.message}")
            -1
        }
    }

    fun releasePrivilegedVirtualDisplay() {
        try {
            shellService?.releaseVirtualDisplay()
        } catch (_: Throwable) {
            // Ignore release errors
        }
    }

    suspend fun createSessionDisplay(
        name: String,
        width: Int = 540,
        height: Int = 1170,
        dpi: Int = 240
    ): Int = withContext(Dispatchers.IO) {
        val svc = shellService ?: return@withContext -1
        try {
            svc.createSessionDisplay(name, width, height, dpi)
        } catch (_: Throwable) {
            -1
        }
    }

    suspend fun releaseSessionDisplay(displayId: Int) = withContext(Dispatchers.IO) {
        releaseSessionDisplaySync(displayId)
    }

    fun releaseSessionDisplaySync(displayId: Int) {
        val svc = shellService ?: return
        try {
            svc.releaseSessionDisplay(displayId)
        } catch (_: Throwable) {
        }
    }

    suspend fun getFileSize(path: String): Long = withContext(Dispatchers.IO) {
        val svc = shellService ?: return@withContext -1L
        try {
            svc.getFileSize(path)
        } catch (_: Throwable) {
            -1L
        }
    }

    suspend fun readFileBase64Chunk(path: String, offset: Long, length: Int): String = withContext(Dispatchers.IO) {
        val svc = shellService ?: return@withContext ""
        try {
            svc.readFileBase64Chunk(path, offset, length)
        } catch (_: Throwable) {
            ""
        }
    }

    fun hasPermission(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                refreshStatus("Shizuku n'est pas actif. Lance-le via Débogage sans fil.")
                return
            }
            if (hasPermission()) {
                bindShellService()
                return
            }
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
        } catch (t: Throwable) {
            refreshStatus("Erreur Shizuku: ${t.message}")
        }
    }

    fun bindShellService() {
        val ctx = appContext ?: return
        if (shellService != null) {
            refreshStatus()
            return
        }
        if (!hasPermission()) {
            refreshStatus("Autorisation Shizuku requise")
            return
        }
        try {
            val pkgInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val appVersionCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode
            }
            val args = Shizuku.UserServiceArgs(
                ComponentName(ctx.packageName, ShellService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("sandbox_shell")
                .version(appVersionCode)
            Shizuku.bindUserService(args, serviceConnection)
        } catch (t: Throwable) {
            AppLogs.log("Erreur bindUserService: ${t.message}")
            refreshStatus("Échec connexion ShellService")
        }
    }

    fun refreshStatus(overrideDetail: String? = null) {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        val granted = alive && hasPermission()
        val bound = alive && granted && shellService != null
        val detail = overrideDetail ?: when {
            !alive -> "Shizuku arrêté — active le Débogage sans fil puis lance Shizuku"
            !granted -> "Shizuku actif — permission requise"
            !bound -> "Connexion au ShellService en cours..."
            else -> "Shizuku prêt (shell privilégié actif)"
        }
        _status.value = ShizukuStatus(
            binderAlive = alive,
            permissionGranted = granted,
            serviceBound = bound,
            detail = detail
        )
    }

    suspend fun exec(command: String): CommandResult = withContext(Dispatchers.IO) {
        val svc = shellService
            ?: return@withContext CommandResult(-1, "", "Shizuku ShellService non connecté")
        try {
            val raw = svc.exec(command)
            val json = JSONObject(raw)
            CommandResult(
                exitCode = json.optInt("exitCode", -1),
                stdout = json.optString("stdout", ""),
                stderr = json.optString("stderr", "")
            )
        } catch (t: Throwable) {
            CommandResult(-1, "", t.message ?: "Erreur Binder")
        }
    }

    /**
     * Parses `pm list users` into a map of userId -> userName.
     */
    private suspend fun listAndroidUsers(): Map<Int, String> {
        val res = exec("pm list users")
        if (res.exitCode != 0) return emptyMap()
        val regex = Regex("""UserInfo\{(\d+):([^:]*):""")
        val result = mutableMapOf<Int, String>()
        res.stdout.lineSequence().forEach { line ->
            val m = regex.find(line)
            if (m != null) {
                val id = m.groupValues[1].toIntOrNull()
                val name = m.groupValues[2]
                if (id != null) {
                    result[id] = name
                }
            }
        }
        return result
    }

    @Volatile
    private var verifiedProfileUserId: Int = -1
    private val installedInProfileCache = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val resolvedComponentCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun clearProfileCaches() {
        verifiedProfileUserId = -1
        installedInProfileCache.clear()
        resolvedComponentCache.clear()
    }

    /**
     * Ensures a dedicated isolated Android profile exists and is started.
     * Returns Pair(userId, null) on success or Pair(-1, errorMessage) on failure.
     * Never silently falls back to user 0.
     */
    suspend fun ensureIsolatedProfile(): Pair<Int, String?> {
        val ctx = appContext ?: return -1 to "Contexte indisponible"
        if (shellService == null) return -1 to "Shizuku non connecté"

        val savedId = AppConfig.getSandboxUserId(ctx)
        if (savedId > 0 && verifiedProfileUserId == savedId) {
            return savedId to null
        }

        val existingUsers = listAndroidUsers()
        if (savedId > 0 && existingUsers.containsKey(savedId)) {
            exec("am start-user $savedId")
            verifiedProfileUserId = savedId
            return savedId to null
        }

        val namedMatch = existingUsers.entries.firstOrNull { (id, name) ->
            id > 0 && name.equals(PROFILE_NAME, ignoreCase = true)
        }
        if (namedMatch != null) {
            AppConfig.setSandboxUserId(ctx, namedMatch.key)
            exec("am start-user ${namedMatch.key}")
            verifiedProfileUserId = namedMatch.key
            AppLogs.log("Profil isolé existant détecté (userId=${namedMatch.key})")
            return namedMatch.key to null
        }

        // Try creating an isolated profile (Clone -> Managed -> Legacy Managed -> Secondary User)
        val createCommands = listOf(
            "pm create-user --profileOf 0 --user-type android.os.usertype.profile.CLONE $PROFILE_NAME",
            "pm create-user --profileOf 0 --user-type android.os.usertype.profile.MANAGED $PROFILE_NAME",
            "pm create-user --profileOf 0 --managed $PROFILE_NAME",
            "pm create-user $PROFILE_NAME"
        )

        val idRegex = Regex("""created user id (\d+)""", RegexOption.IGNORE_CASE)
        var lastError = ""
        for (cmd in createCommands) {
            val res = exec(cmd)
            val combined = "${res.stdout}\n${res.stderr}".trim()
            val match = idRegex.find(combined)
            val createdId = match?.groupValues?.get(1)?.toIntOrNull()
            if (res.exitCode == 0 && createdId != null && createdId > 0) {
                AppConfig.setSandboxUserId(ctx, createdId)
                exec("am start-user $createdId")
                delay(400)
                verifiedProfileUserId = createdId
                AppLogs.log("Profil isolé créé (userId=$createdId)")
                return createdId to null
            }
            if (combined.isNotBlank()) {
                lastError = combined
            }
        }

        val errMsg = lastError.ifBlank { "Impossible de créer un profil Android isolé sur cet appareil." }
        AppLogs.log("Échec création profil isolé : $errMsg")
        return -1 to errMsg
    }

    suspend fun installAppInProfile(packageName: String, userId: Int): CommandResult {
        val cacheKey = "$userId:$packageName"
        if (installedInProfileCache.contains(cacheKey)) {
            return CommandResult(0, "Déjà installé dans user $userId (cache)", "")
        }
        val check = exec("pm list packages --user $userId ${shellQuote(packageName)}")
        val alreadyInstalled = check.exitCode == 0 &&
            check.stdout.lineSequence().any { it.trim() == "package:$packageName" }
        if (alreadyInstalled) {
            installedInProfileCache.add(cacheKey)
            return CommandResult(0, "Déjà installé dans user $userId", "")
        }
        val res = exec("pm install-existing --user $userId ${shellQuote(packageName)}")
        if (res.exitCode == 0) {
            installedInProfileCache.add(cacheKey)
            AppLogs.log("App isolée installée : $packageName (userId=$userId)")
        }
        return res
    }

    private val appItemCache = java.util.concurrent.ConcurrentHashMap<String, InstalledAppItem>()

    fun invalidateAppItemCache(packageName: String? = null) {
        if (packageName == null) {
            appItemCache.clear()
        } else {
            appItemCache.remove(packageName)
        }
    }

    fun getCachedAppItem(packageName: String): InstalledAppItem? = appItemCache[packageName]

    suspend fun uninstallAppFromProfile(packageName: String, userId: Int): CommandResult {
        invalidateAppItemCache(packageName)
        installedInProfileCache.remove("$userId:$packageName")
        resolvedComponentCache.remove("$userId:$packageName")
        return exec("pm uninstall --user $userId ${shellQuote(packageName)}")
    }

    suspend fun deleteIsolatedProfile(): CommandResult {
        val ctx = appContext ?: return CommandResult(-1, "", "Contexte indisponible")
        val userId = AppConfig.getSandboxUserId(ctx)
        if (userId <= 0) {
            return CommandResult(0, "Aucun profil isolé actif", "")
        }
        val res = exec("pm remove-user $userId")
        if (res.exitCode == 0) {
            invalidateAppItemCache()
            clearProfileCaches()
            AppConfig.setSandboxUserId(ctx, -1)
            AppLogs.log("Profil isolé supprimé (userId=$userId)")
        }
        return res
    }

    suspend fun resolveExistingSandboxUserId(): Int {
        val ctx = appContext ?: return -1
        val saved = AppConfig.getSandboxUserId(ctx)
        if (saved > 0) return saved
        if (shellService == null) return -1
        val namedMatch = listAndroidUsers().entries.firstOrNull { (id, name) ->
            id > 0 && name.equals(PROFILE_NAME, ignoreCase = true)
        }
        if (namedMatch != null) {
            AppConfig.setSandboxUserId(ctx, namedMatch.key)
            return namedMatch.key
        }
        return -1
    }

    suspend fun listSandboxThirdPartyPackagesWithPaths(userId: Int): Map<String, String> {
        if (userId <= 0 || shellService == null) return emptyMap()
        val selfPkg = appContext?.packageName
        val res = exec("pm list packages --user $userId -3 -f")
        if (res.exitCode != 0) return emptyMap()
        val out = LinkedHashMap<String, String>()
        res.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .forEach { line ->
                val body = line.removePrefix("package:").trim()
                val eqIdx = body.lastIndexOf('=')
                if (eqIdx > 0 && eqIdx < body.lastIndex) {
                    val apkPath = body.substring(0, eqIdx).trim()
                    val pkg = body.substring(eqIdx + 1).trim()
                    if (pkg.isNotEmpty() && pkg != selfPkg) {
                        out[pkg] = apkPath
                    }
                }
            }
        return out
    }

    suspend fun listSandboxThirdPartyPackages(userId: Int): Set<String> {
        return listSandboxThirdPartyPackagesWithPaths(userId).keys
    }

    suspend fun getSandboxPackageBaseApk(packageName: String, userId: Int): String? {
        if (userId <= 0 || shellService == null) return null
        val res = exec("pm path --user $userId ${shellQuote(packageName)}")
        if (res.exitCode != 0) return null
        val paths = res.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() }
            .toList()
        return paths.firstOrNull { it.endsWith("/base.apk") } ?: paths.firstOrNull()
    }

    @Suppress("DEPRECATION")
    suspend fun loadAppItemForPackage(
        context: Context,
        packageName: String,
        sandboxUserId: Int,
        preloadedApkPath: String? = null
    ): InstalledAppItem? = withContext(Dispatchers.IO) {
        appItemCache[packageName]?.let { return@withContext it }

        val pm = context.packageManager
        try {
            val ai = pm.getApplicationInfo(packageName, 0)
            val item = InstalledAppItem(
                packageName = packageName,
                label = pm.getApplicationLabel(ai).toString(),
                icon = pm.getApplicationIcon(ai)
            )
            appItemCache[packageName] = item
            return@withContext item
        } catch (_: Throwable) {
            // App is not installed on host user 0 — check sandbox profile APK
        }

        if (sandboxUserId <= 0 || shellService == null) return@withContext null
        val apkPath = preloadedApkPath?.takeIf { it.isNotBlank() }
            ?: getSandboxPackageBaseApk(packageName, sandboxUserId)
            ?: return@withContext null
        try {
            val pkgInfo = pm.getPackageArchiveInfo(apkPath, 0)
            val appInfo = pkgInfo?.applicationInfo?.apply {
                sourceDir = apkPath
                publicSourceDir = apkPath
            }
            if (appInfo != null) {
                val label = runCatching { appInfo.loadLabel(pm).toString() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: packageName.substringAfterLast('.')
                val icon = runCatching { appInfo.loadIcon(pm) }.getOrNull()
                val item = InstalledAppItem(
                    packageName = packageName,
                    label = label,
                    icon = icon
                )
                appItemCache[packageName] = item
                return@withContext item
            }
        } catch (_: Throwable) {
            // Fall back to package-based label if archive metadata cannot be read
        }
        val fallback = InstalledAppItem(
            packageName = packageName,
            label = packageName.substringAfterLast('.'),
            icon = null
        )
        appItemCache[packageName] = fallback
        fallback
    }

    suspend fun listApps(includeSystem: Boolean = false): List<AppInfo> = withContext(Dispatchers.IO) {
        val ctx = appContext ?: return@withContext emptyList()
        val pm = ctx.packageManager
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
            addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = pm.queryIntentActivities(intent, 0)
        val appsByPkg = linkedMapOf<String, AppInfo>()
        resolveInfos
            .filter {
                val appInfo = it.activityInfo.applicationInfo
                includeSystem || (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
            }
            .forEach {
                val pkg = it.activityInfo.packageName
                if (!appsByPkg.containsKey(pkg)) {
                    appsByPkg[pkg] = AppInfo(
                        packageName = pkg,
                        label = it.loadLabel(pm).toString()
                    )
                }
            }

        if (AppConfig.isIsolationEnabled(ctx) && shellService != null) {
            val uid = resolveExistingSandboxUserId()
            if (uid > 0) {
                val sandboxPkgs = listSandboxThirdPartyPackages(uid)
                for (pkg in sandboxPkgs) {
                    if (!appsByPkg.containsKey(pkg)) {
                        val item = loadAppItemForPackage(ctx, pkg, uid)
                        appsByPkg[pkg] = AppInfo(
                            packageName = pkg,
                            label = item?.label ?: pkg.substringAfterLast('.')
                        )
                    }
                }
            }
        }

        appsByPkg.values.sortedBy { it.label.lowercase() }
    }

    /**
     * Mutes or unmutes speaker (PLAY_AUDIO + TAKE_AUDIO_FOCUS) and microphone (RECORD_AUDIO)
     * strictly for a single package inside the isolated sandbox profile (never user 0).
     */
    suspend fun applySandboxAudioMicPolicyForPackage(
        packageName: String,
        userId: Int,
        muted: Boolean
    ): CommandResult {
        if (userId <= 0) {
            return CommandResult(-1, "", "Profil isolé requis (userId=$userId)")
        }
        val qPkg = shellQuote(packageName)
        val audioMode = if (muted) "ignore" else "allow"
        val micMode = if (muted) "ignore" else "default"
        return exec(
            "cmd appops set --user $userId $qPkg PLAY_AUDIO $audioMode; " +
                "cmd appops set --user $userId $qPkg TAKE_AUDIO_FOCUS $audioMode; " +
                "cmd appops set --user $userId $qPkg RECORD_AUDIO $micMode"
        )
    }

    /**
     * Applies the sandbox speaker + microphone mute policy to all apps present in the isolated
     * sandbox profile (third-party sandbox packages + pinned drawer apps), strictly for --user <uid>.
     * Returns Pair(appliedCount, errorMessageOrNull).
     */
    suspend fun applySandboxAudioMicPolicyAll(muted: Boolean): Pair<Int, String?> {
        val ctx = appContext ?: return 0 to "Contexte indisponible"
        if (shellService == null) return 0 to "Shizuku non connecté"
        val userId = resolveExistingSandboxUserId()
        if (userId <= 0) return 0 to null

        val selfPkg = ctx.packageName
        val packages = linkedSetOf<String>()
        packages.addAll(listSandboxThirdPartyPackages(userId))
        packages.addAll(AppConfig.getPinnedApps(ctx))
        packages.remove(selfPkg)
        if (packages.isEmpty()) return 0 to null

        val audioMode = if (muted) "ignore" else "allow"
        val micMode = if (muted) "ignore" else "default"
        val quotedList = packages.joinToString(" ") { shellQuote(it) }
        val cmd = "for p in $quotedList; do " +
            "cmd appops set --user $userId \"\$p\" PLAY_AUDIO $audioMode 2>/dev/null; " +
            "cmd appops set --user $userId \"\$p\" TAKE_AUDIO_FOCUS $audioMode 2>/dev/null; " +
            "cmd appops set --user $userId \"\$p\" RECORD_AUDIO $micMode 2>/dev/null; " +
            "done"
        val res = exec(cmd)
        return if (res.exitCode == 0) {
            AppLogs.log(
                if (muted) "Son & micro coupés dans le sandbox (${packages.size} app(s), userId=$userId)"
                else "Son & micro réactivés dans le sandbox (${packages.size} app(s), userId=$userId)"
            )
            packages.size to null
        } else {
            val err = res.stderr.ifBlank { res.stdout }.trim().ifBlank { "Échec appops" }
            0 to err
        }
    }

    private val sandboxSystemCameraPackages = setOf(
        "com.sec.android.app.camera",
        "com.android.camera",
        "com.android.camera2",
        "com.google.android.GoogleCamera",
        "com.oplus.camera",
        "com.oneplus.camera",
        "com.huawei.camera",
        "com.xiaomi.camera"
    )

    private suspend fun listSandboxPackageUids(userId: Int): Map<String, Int> {
        if (userId <= 0) return emptyMap()
        val minUid = userId * 100000
        val res = exec("pm list packages -U --user $userId")
        if (res.exitCode != 0) return emptyMap()
        val map = LinkedHashMap<String, Int>()
        for (line in res.stdout.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("package:")) continue
            val uidIdx = trimmed.indexOf(" uid:")
            if (uidIdx <= 8) continue
            val pkg = trimmed.substring(8, uidIdx).trim()
            val uid = trimmed.substring(uidIdx + 5).trim().toIntOrNull() ?: continue
            if (pkg.isNotEmpty() && uid >= minUid) {
                map[pkg] = uid
            }
        }
        return map
    }

    /**
     * Disables or re-enables front and rear cameras strictly for a single package inside the
     * isolated sandbox profile (never user 0). Uses UID-level + package-level CAMERA appops deny,
     * runtime permission revoke/grant, and disable-user/enable for dedicated system camera apps.
     */
    suspend fun applySandboxCameraPolicyForPackage(
        packageName: String,
        userId: Int,
        disabled: Boolean
    ): CommandResult {
        if (userId <= 0) {
            return CommandResult(-1, "", "Profil isolé requis (userId=$userId)")
        }
        val qPkg = shellQuote(packageName)
        val minUid = userId * 100000
        val camMode = if (disabled) "deny" else "default"
        val sb = StringBuilder()
        if (!disabled && packageName in sandboxSystemCameraPackages) {
            sb.append("pm enable --user $userId $qPkg 2>/dev/null; ")
        }
        sb.append("u=\$(pm list packages -U --user $userId $qPkg 2>/dev/null | grep -m1 \"^package:\$(printf '%s' $qPkg) \" | sed -n 's/.*uid://p'); ")
        sb.append("cmd appops set --user $userId $qPkg CAMERA $camMode 2>/dev/null; ")
        sb.append("if [ -n \"\$u\" ] && [ \"\$u\" -ge $minUid ] 2>/dev/null; then cmd appops set --uid \"\$u\" CAMERA $camMode 2>/dev/null; fi; ")
        if (disabled) {
            sb.append("pm revoke --user $userId $qPkg android.permission.CAMERA 2>/dev/null; ")
            if (packageName in sandboxSystemCameraPackages) {
                sb.append("pm disable-user --user $userId $qPkg 2>/dev/null; ")
            }
        } else {
            sb.append("pm grant --user $userId $qPkg android.permission.CAMERA 2>/dev/null; ")
        }
        sb.append("true")
        return exec(sb.toString())
    }

    /**
     * Applies the sandbox camera disable policy to all apps present in the isolated sandbox
     * profile (third-party sandbox packages + pinned drawer apps + system camera apps), strictly
     * for --user <uid> and UIDs >= userId * 100000 (never user 0).
     * Returns Pair(appliedCount, errorMessageOrNull).
     */
    suspend fun applySandboxCameraPolicyAll(disabled: Boolean): Pair<Int, String?> {
        val ctx = appContext ?: return 0 to "Contexte indisponible"
        if (shellService == null) return 0 to "Shizuku non connecté"
        val userId = resolveExistingSandboxUserId()
        if (userId <= 0) return 0 to null

        val selfPkg = ctx.packageName
        val uidMap = listSandboxPackageUids(userId)
        val packages = linkedSetOf<String>()
        packages.addAll(listSandboxThirdPartyPackages(userId))
        packages.addAll(AppConfig.getPinnedApps(ctx))
        for (camPkg in sandboxSystemCameraPackages) {
            if (camPkg in uidMap) packages.add(camPkg)
        }
        packages.remove(selfPkg)
        if (packages.isEmpty()) return 0 to null

        val camMode = if (disabled) "deny" else "default"
        val sb = StringBuilder()
        for (pkg in packages) {
            val qPkg = shellQuote(pkg)
            val uid = uidMap[pkg]
            if (!disabled && pkg in sandboxSystemCameraPackages) {
                sb.append("pm enable --user $userId $qPkg 2>/dev/null; ")
            }
            sb.append("cmd appops set --user $userId $qPkg CAMERA $camMode 2>/dev/null; ")
            if (uid != null && uid >= userId * 100000) {
                sb.append("cmd appops set --uid $uid CAMERA $camMode 2>/dev/null; ")
            }
            if (disabled) {
                sb.append("pm revoke --user $userId $qPkg android.permission.CAMERA 2>/dev/null; ")
                if (pkg in sandboxSystemCameraPackages) {
                    sb.append("pm disable-user --user $userId $qPkg 2>/dev/null; ")
                }
            } else {
                sb.append("pm grant --user $userId $qPkg android.permission.CAMERA 2>/dev/null; ")
            }
        }
        sb.append("true")
        val res = exec(sb.toString())
        return if (res.exitCode == 0) {
            AppLogs.log(
                if (disabled) "Caméras désactivées dans le sandbox (${packages.size} app(s), userId=$userId)"
                else "Caméras réactivées dans le sandbox (${packages.size} app(s), userId=$userId)"
            )
            packages.size to null
        } else {
            val err = res.stderr.ifBlank { res.stdout }.trim().ifBlank { "Échec blocage caméras" }
            0 to err
        }
    }

    suspend fun launchApp(packageName: String, displayId: Int): CommandResult {
        SandboxDisplayManager.upgradeToPrivilegedIfNeeded()
        val effectiveDisplayId = displayId

        val ctx = appContext
        val isolated = ctx != null && AppConfig.isIsolationEnabled(ctx)

        val targetUserId = if (isolated) {
            val (uid, err) = ensureIsolatedProfile()
            if (uid <= 0) {
                return CommandResult(-1, "", "Profil isolé indisponible : $err")
            }
            val installRes = installAppInProfile(packageName, uid)
            if (installRes.exitCode != 0) {
                val installErr = installRes.stderr.ifBlank { installRes.stdout }.trim()
                return CommandResult(-1, "", "Échec clonage dans le profil isolé (user $uid) : $installErr")
            }
            if (ctx != null && AppConfig.isSandboxAudioMicMuted(ctx)) {
                applySandboxAudioMicPolicyForPackage(packageName, uid, muted = true)
            }
            if (ctx != null && AppConfig.isSandboxCameraDisabled(ctx)) {
                applySandboxCameraPolicyForPackage(packageName, uid, disabled = true)
            }
            uid
        } else {
            0
        }

        val compCacheKey = "$targetUserId:$packageName"
        val targetComponent = resolvedComponentCache[compCacheKey] ?: run {
            val hostComp = ctx?.packageManager
                ?.getLaunchIntentForPackage(packageName)
                ?.component
                ?.flattenToShortString()
            val resolved = hostComp ?: run {
                val launcherRes = exec(
                    "cmd package resolve-activity --brief --user $targetUserId " +
                        "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                        "${shellQuote(packageName)} | tail -n 1"
                )
                launcherRes.stdout.trim().takeIf { it.contains("/") } ?: run {
                    val fallbackRes = exec("cmd package resolve-activity --brief --user $targetUserId ${shellQuote(packageName)} | tail -n 1")
                    fallbackRes.stdout.trim().takeIf { it.contains("/") }.orEmpty()
                }
            }
            if (resolved.isNotBlank()) {
                resolvedComponentCache[compCacheKey] = resolved
            }
            resolved
        }

        if (targetComponent.isBlank()) {
            return CommandResult(-1, "", "Activité principale introuvable pour $packageName")
        }

        val cmd = "am start --user $targetUserId --display $effectiveDisplayId -f 0x10000000 -n ${shellQuote(targetComponent)}"
        val res = exec(cmd)
        if (res.exitCode == 0 && effectiveDisplayId == SandboxDisplayManager.displayId.value) {
            SandboxDisplayManager.requestImmediateFrame()
        }
        return res
    }

    suspend fun stopApp(packageName: String): CommandResult {
        val ctx = appContext
        val userId = if (ctx != null && AppConfig.isIsolationEnabled(ctx)) {
            AppConfig.getSandboxUserId(ctx)
        } else {
            -1
        }
        return if (userId > 0) {
            exec("am force-stop --user $userId ${shellQuote(packageName)}")
        } else {
            exec("am force-stop ${shellQuote(packageName)}")
        }
    }

    private suspend fun resolveTargetUserId(): Pair<Int, String?> {
        val ctx = appContext
        val isolated = ctx != null && AppConfig.isIsolationEnabled(ctx)
        return if (isolated) {
            ensureIsolatedProfile()
        } else {
            0 to null
        }
    }

    suspend fun openAppInfo(packageName: String): CommandResult {
        val (uid, err) = resolveTargetUserId()
        if (uid < 0) return CommandResult(-1, "", "Profil isolé indisponible : $err")
        val cmd = "am start --user $uid --display 0 -f 0x10000000 " +
            "-a android.settings.APPLICATION_DETAILS_SETTINGS " +
            "-d ${shellQuote("package:$packageName")}"
        return exec(cmd)
    }

    suspend fun openAppNotificationSettings(packageName: String): CommandResult {
        val (uid, err) = resolveTargetUserId()
        if (uid < 0) return CommandResult(-1, "", "Profil isolé indisponible : $err")
        val cmd = "am start --user $uid --display 0 -f 0x10000000 " +
            "-a android.settings.APP_NOTIFICATION_SETTINGS " +
            "--es android.provider.extra.APP_PACKAGE ${shellQuote(packageName)}"
        return exec(cmd)
    }

    suspend fun launchShortcutIntent(
        packageName: String,
        action: String?,
        targetClass: String?,
        dataUri: String?
    ): CommandResult {
        val (uid, err) = resolveTargetUserId()
        if (uid < 0) return CommandResult(-1, "", "Profil isolé indisponible : $err")
        if (uid > 0) {
            val installRes = installAppInProfile(packageName, uid)
            if (installRes.exitCode != 0) {
                val installErr = installRes.stderr.ifBlank { installRes.stdout }.trim()
                return CommandResult(-1, "", "Échec clonage dans le profil isolé (user $uid) : $installErr")
            }
            val ctx = appContext
            if (ctx != null && AppConfig.isSandboxAudioMicMuted(ctx)) {
                applySandboxAudioMicPolicyForPackage(packageName, uid, muted = true)
            }
            if (ctx != null && AppConfig.isSandboxCameraDisabled(ctx)) {
                applySandboxCameraPolicyForPackage(packageName, uid, disabled = true)
            }
        }
        val parts = mutableListOf("am", "start", "--user", uid.toString(), "--display", "0", "-f", "0x10000000")
        if (!action.isNullOrBlank()) {
            parts.add("-a")
            parts.add(shellQuote(action))
        }
        if (!targetClass.isNullOrBlank()) {
            val component = if (targetClass.contains('/')) targetClass else "$packageName/$targetClass"
            parts.add("-n")
            parts.add(shellQuote(component))
        } else {
            parts.add("-p")
            parts.add(shellQuote(packageName))
        }
        if (!dataUri.isNullOrBlank()) {
            parts.add("-d")
            parts.add(shellQuote(dataUri))
        }
        return exec(parts.joinToString(" "))
    }

    fun injectMotionEvent(
        displayId: Int,
        action: Int,
        x: Float,
        y: Float,
        downTimeMs: Long,
        eventTimeMs: Long,
    ): Boolean {
        return try {
            shellService?.injectMotionEvent(displayId, action, x, y, downTimeMs, eventTimeMs) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun tap(x: Int, y: Int, displayId: Int): CommandResult {
        val downTime = android.os.SystemClock.uptimeMillis()
        val downOk = injectMotionEvent(displayId, android.view.MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), downTime, downTime)
        if (downOk) {
            delay(35)
            val upTime = android.os.SystemClock.uptimeMillis()
            val upOk = injectMotionEvent(displayId, android.view.MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), downTime, upTime)
            if (upOk) {
                return CommandResult(0, "injected", "")
            }
        }
        return exec("input -d $displayId tap $x $y")
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, displayId: Int): CommandResult {
        val clampedDuration = durationMs.coerceIn(50, 5000)
        val downTime = android.os.SystemClock.uptimeMillis()
        if (injectMotionEvent(displayId, android.view.MotionEvent.ACTION_DOWN, x1.toFloat(), y1.toFloat(), downTime, downTime)) {
            val steps = (clampedDuration / 25).coerceIn(4, 24)
            val stepDelay = (clampedDuration / steps).toLong().coerceAtLeast(10L)
            var allOk = true
            for (i in 1..steps) {
                delay(stepDelay)
                val fraction = i.toFloat() / steps.toFloat()
                val curX = x1 + (x2 - x1) * fraction
                val curY = y1 + (y2 - y1) * fraction
                val now = android.os.SystemClock.uptimeMillis()
                if (!injectMotionEvent(displayId, android.view.MotionEvent.ACTION_MOVE, curX, curY, downTime, now)) {
                    allOk = false
                    break
                }
            }
            val upTime = android.os.SystemClock.uptimeMillis()
            val upOk = injectMotionEvent(displayId, android.view.MotionEvent.ACTION_UP, x2.toFloat(), y2.toFloat(), downTime, upTime)
            if (allOk && upOk) {
                return CommandResult(0, "injected", "")
            }
        }
        return exec("input -d $displayId swipe $x1 $y1 $x2 $y2 $clampedDuration")
    }

    suspend fun longPress(x: Int, y: Int, durationMs: Int = 800, displayId: Int): CommandResult {
        val clampedDuration = durationMs.coerceIn(300, 5000)
        val downTime = android.os.SystemClock.uptimeMillis()
        if (injectMotionEvent(displayId, android.view.MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), downTime, downTime)) {
            delay(clampedDuration.toLong())
            val upTime = android.os.SystemClock.uptimeMillis()
            if (injectMotionEvent(displayId, android.view.MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), downTime, upTime)) {
                return CommandResult(0, "injected", "")
            }
        }
        return exec("input -d $displayId swipe $x $y $x $y $clampedDuration")
    }

    suspend fun typeText(text: String, displayId: Int): CommandResult {
        val hasNonAscii = text.any { it != '\n' && (it.code < 32 || it.code > 126) }
        val textToType = if (hasNonAscii) {
            val ctx = appContext
            clipboardLock.withLock {
                var previousClip: ClipData? = null
                val copied = if (ctx != null) {
                    try {
                        withContext(Dispatchers.Main) {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            if (cm != null) {
                                previousClip = runCatching { cm.primaryClip }.getOrNull()
                                val tempClip = ClipData.newPlainText("sandbox-mcp", text)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    tempClip.description.extras = PersistableBundle().apply {
                                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                    }
                                }
                                cm.setPrimaryClip(tempClip)
                                true
                            } else {
                                false
                            }
                        }
                    } catch (_: Throwable) {
                        false
                    }
                } else {
                    false
                }
                if (copied && ctx != null) {
                    try {
                        val pasteResult = if (injectKeyEvent(displayId, android.view.KeyEvent.KEYCODE_PASTE)) {
                            CommandResult(0, "injected", "")
                        } else {
                            exec("input -d $displayId keyevent 279")
                        }
                        delay(120)
                        return pasteResult
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main) {
                            try {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                if (cm != null) {
                                    val restore = previousClip
                                    if (restore != null) {
                                        cm.setPrimaryClip(restore)
                                    } else {
                                        cm.clearPrimaryClip()
                                    }
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            }
            java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        } else {
            text
        }

        if (textToType.contains('\n')) {
            val lines = textToType.split('\n')
            var lastResult = CommandResult(0, "", "")
            for (i in lines.indices) {
                val line = lines[i]
                if (line.isNotEmpty()) {
                    lastResult = exec("input -d $displayId text ${shellQuote(line.replace(" ", "%s"))}")
                }
                if (i < lines.lastIndex) {
                    lastResult = if (injectKeyEvent(displayId, android.view.KeyEvent.KEYCODE_ENTER)) {
                        CommandResult(0, "injected", "")
                    } else {
                        exec("input -d $displayId keyevent 66")
                    }
                }
            }
            return lastResult
        }

        // Android's `input text` treats %s as space.
        val encoded = textToType.replace(" ", "%s")
        return exec("input -d $displayId text ${shellQuote(encoded)}")
    }

    fun injectKeyEvent(displayId: Int, keyCode: Int): Boolean {
        return try {
            shellService?.injectKeyEvent(displayId, keyCode) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun pressKey(key: String, displayId: Int): CommandResult {
        val keyCode = SecurityValidators.validateKeyInput(key)
            ?: return CommandResult(-1, "", "Touche invalide: $key")
        val numericCode = keyCode.toIntOrNull()
            ?: android.view.KeyEvent.keyCodeFromString(keyCode)
        if (numericCode > 0 && injectKeyEvent(displayId, numericCode)) {
            return CommandResult(0, "injected", "")
        }
        return exec("input -d $displayId keyevent ${shellQuote(keyCode)}")
    }

    /**
     * Dumps the UI accessibility tree strictly for the given virtual displayId (never display 0).
     */
    suspend fun dumpUiTree(displayId: Int): String = withContext(Dispatchers.IO) {
        val svc = shellService ?: return@withContext JSONObject().apply {
            put("ok", false)
            put("error", "Shizuku ShellService non connecté")
        }.toString()
        try {
            svc.dumpUiTreeForDisplay(displayId)
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("error", t.message ?: t.javaClass.simpleName)
            }.toString()
        }
    }

    suspend fun captureScreenshot(displayId: Int): ScreenshotResult? {
        // Only use ImageReader when capturing the primary sandbox virtual display.
        if (displayId == SandboxDisplayManager.displayId.value) {
            SandboxDisplayManager.captureFreshJpegBase64()?.let { (b64, w, h) ->
                return ScreenshotResult(b64, "image/jpeg", w, h)
            }
        }

        // Fallback (and secondary session displays): privileged screencap to a unique temp path.
        val shotPath = "/data/local/tmp/sandbox_screen_${displayId}_${UUID.randomUUID().toString().take(8)}.png"
        val qShotPath = shellQuote(shotPath)
        try {
            val cap = exec("screencap -d $displayId -p $qShotPath")
            if (cap.exitCode != 0) return null

            val b64 = withContext(Dispatchers.IO) {
                val svc = shellService ?: return@withContext null
                val totalSize = svc.getFileSize(shotPath)
                if (totalSize <= 0 || totalSize > 6L * 1024 * 1024) return@withContext null

                val out = ByteArrayOutputStream(totalSize.toInt())
                var offset = 0L
                while (offset < totalSize) {
                    val chunkB64 = svc.readFileBase64Chunk(shotPath, offset, CHUNK_SIZE)
                    if (chunkB64.isBlank()) break
                    val decoded = Base64.decode(chunkB64, Base64.NO_WRAP)
                    out.write(decoded)
                    offset += decoded.size
                }
                if (out.size() == 0) null else Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } ?: return null

            return ScreenshotResult(b64, "image/png", 0, 0)
        } finally {
            exec("rm -f $qShotPath")
        }
    }

    private fun shellQuote(value: String): String = SecurityValidators.shellQuote(value)
}
