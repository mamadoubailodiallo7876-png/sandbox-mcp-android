package com.sandboxmcp.app

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Downloads the latest APK from GitHub Releases and installs it silently via Shizuku
 * (with automatic app relaunch), falling back to the standard Android installer if Shizuku is off.
 */
object AppUpdater {
    private const val LATEST_APK_URL =
        "https://github.com/mamadoubailodiallo7876-png/sandbox-mcp-android/releases/download/latest/app-debug.apk"

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun downloadAndInstall(
        context: Context,
        onProgress: suspend (String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            onProgress("Téléchargement...")
            val dir = context.getExternalFilesDir(null) ?: context.cacheDir
            val apkFile = File(dir, "sandbox_update.apk")
            if (apkFile.exists()) apkFile.delete()

            val request = Request.Builder()
                .url(LATEST_APK_URL)
                .header("Cache-Control", "no-cache")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Échec téléchargement HTTP ${response.code}")
                    )
                }
                val body = response.body
                    ?: return@withContext Result.failure(IllegalStateException("Réponse vide"))
                val totalBytes = body.contentLength()
                var downloaded = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct && pct % 10 == 0) {
                                    lastPct = pct
                                    onProgress("Téléch. $pct%")
                                }
                            }
                        }
                    }
                }
            }

            if (!apkFile.exists() || apkFile.length() < 100_000L) {
                return@withContext Result.failure(IllegalStateException("APK téléchargé invalide"))
            }

            if (ShizukuBridge.isShellBound()) {
                onProgress("Installation...")
                val quotedPath = "'" + apkFile.absolutePath.replace("'", "'\\''") + "'"
                val cpRes = ShizukuBridge.exec("cp $quotedPath /data/local/tmp/sandbox_update.apk && chmod 644 /data/local/tmp/sandbox_update.apk")
                if (cpRes.exitCode != 0) {
                    AppLogs.log("Échec copie MAJ (code ${cpRes.exitCode}) : ${cpRes.stderr}")
                } else {
                    val restartFlag = if (SandboxService.isRunning.value) " --ez auto_start true" else ""
                    val installCmd =
                        "rm -f /data/local/tmp/sandbox_update.log && " +
                            "setsid nohup sh -c 'pm install -r -d /data/local/tmp/sandbox_update.apk > /data/local/tmp/sandbox_update.log 2>&1; " +
                            "STATUS=\$?; rm -f /data/local/tmp/sandbox_update.apk; " +
                            "if [ \$STATUS -eq 0 ]; then sleep 1; am start -n com.sandboxmcp.app/.MainActivity$restartFlag; fi' " +
                            "</dev/null >/dev/null 2>&1 &"
                    val res = ShizukuBridge.exec(installCmd)
                    if (res.exitCode == 0) {
                        AppLogs.log("Installation MAJ lancée via Shizuku (log: /data/local/tmp/sandbox_update.log)")
                        return@withContext Result.success("Installation automatique lancée, l'app va redémarrer...")
                    } else {
                        AppLogs.log("Échec lancement MAJ Shizuku (code ${res.exitCode}) : ${res.stderr}")
                    }
                }
            }

            // Fallback: standard Android package installer
            withContext(Dispatchers.Main) {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
            }
            Result.success("Installateur Android ouvert")
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}
