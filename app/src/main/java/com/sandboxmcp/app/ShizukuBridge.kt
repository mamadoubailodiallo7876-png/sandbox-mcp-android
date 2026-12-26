package com.sandboxmcp.app

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream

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

data class ShizukuStatus(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val detail: String = "En attente de Shizuku"
)

/**
 * Coordinates Shizuku permission, UserService binding, and privileged sandbox commands
 * (launch app on virtual display, tap, swipe, type, screencap, UI dump).
 */
object ShizukuBridge {
    private const val REQUEST_CODE_SHIZUKU = 1001
    private const val UI_DUMP_PATH = "/data/local/tmp/sandbox_ui.xml"
    private const val SCREENSHOT_PATH = "/data/local/tmp/sandbox_screen.png"
    private const val CHUNK_SIZE = 192 * 1024 // 192 KB raw bytes -> safe under Binder 1 MB limit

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
            refreshStatus()
            AppLogs.log("ShellService Shizuku connecté")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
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
            val args = Shizuku.UserServiceArgs(
                ComponentName(ctx.packageName, ShellService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("sandbox_shell")
                .version(1)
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

    suspend fun listApps(includeSystem: Boolean = false): List<AppInfo> = withContext(Dispatchers.IO) {
        val ctx = appContext ?: return@withContext emptyList()
        val pm = ctx.packageManager
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
            addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = pm.queryIntentActivities(intent, 0)
        resolveInfos
            .filter {
                val appInfo = it.activityInfo.applicationInfo
                includeSystem || (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
            }
            .map {
                AppInfo(
                    packageName = it.activityInfo.packageName,
                    label = it.loadLabel(pm).toString()
                )
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    suspend fun launchApp(packageName: String, displayId: Int): CommandResult {
        val ctx = appContext
        val component = ctx?.packageManager
            ?.getLaunchIntentForPackage(packageName)
            ?.component
            ?.flattenToShortString()

        val targetComponent = component ?: run {
            val res = exec("cmd package resolve-activity --brief ${shellQuote(packageName)} | tail -n 1")
            res.stdout.trim().takeIf { it.contains("/") }.orEmpty()
        }

        val cmd = if (targetComponent.isNotBlank()) {
            "am start --display $displayId -n ${shellQuote(targetComponent)}"
        } else {
            "monkey -p ${shellQuote(packageName)} -c android.intent.category.LAUNCHER 1"
        }
        return exec(cmd)
    }

    suspend fun stopApp(packageName: String): CommandResult {
        return exec("am force-stop ${shellQuote(packageName)}")
    }

    suspend fun tap(x: Int, y: Int, displayId: Int): CommandResult {
        return exec("input -d $displayId tap $x $y")
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, displayId: Int): CommandResult {
        return exec("input -d $displayId swipe $x1 $y1 $x2 $y2 $durationMs")
    }

    suspend fun typeText(text: String, displayId: Int): CommandResult {
        // Android's `input text` treats %s as space.
        val encoded = text.replace(" ", "%s")
        return exec("input -d $displayId text ${shellQuote(encoded)}")
    }

    suspend fun pressKey(key: String, displayId: Int): CommandResult {
        val keyCode = when (key.lowercase()) {
            "home" -> "3"
            "back" -> "4"
            "enter" -> "66"
            "tab" -> "61"
            "del", "backspace" -> "67"
            "menu" -> "82"
            "recents", "app_switch" -> "187"
            "power" -> "26"
            "volume_up" -> "24"
            "volume_down" -> "25"
            else -> key
        }
        return exec("input -d $displayId keyevent ${shellQuote(keyCode)}")
    }

    suspend fun dumpUiTree(displayId: Int): String {
        val dumpRes = exec("uiautomator dump --compressed $UI_DUMP_PATH")
        if (dumpRes.exitCode != 0) {
            // Fallback without --compressed
            val fallback = exec("uiautomator dump $UI_DUMP_PATH")
            if (fallback.exitCode != 0) {
                return ""
            }
        }
        return withContext(Dispatchers.IO) {
            shellService?.readTextFile(UI_DUMP_PATH, 512 * 1024).orEmpty()
        }
    }

    suspend fun captureScreenshotBase64(displayId: Int): String? {
        // First try ImageReader on our VirtualDisplay (fastest, zero shell overhead)
        SandboxDisplayManager.capturePngBase64()?.let { return it }

        // Fallback to privileged screencap via Shizuku
        val cap = exec("screencap -d $displayId -p $SCREENSHOT_PATH")
        if (cap.exitCode != 0) return null

        return withContext(Dispatchers.IO) {
            val svc = shellService ?: return@withContext null
            val totalSize = svc.getFileSize(SCREENSHOT_PATH)
            if (totalSize <= 0 || totalSize > 6L * 1024 * 1024) return@withContext null

            val out = ByteArrayOutputStream(totalSize.toInt())
            var offset = 0L
            while (offset < totalSize) {
                val chunkB64 = svc.readFileBase64Chunk(SCREENSHOT_PATH, offset, CHUNK_SIZE)
                if (chunkB64.isBlank()) break
                val decoded = Base64.decode(chunkB64, Base64.NO_WRAP)
                out.write(decoded)
                offset += decoded.size
            }
            if (out.size() == 0) null else Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
    }

    private fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }
}
