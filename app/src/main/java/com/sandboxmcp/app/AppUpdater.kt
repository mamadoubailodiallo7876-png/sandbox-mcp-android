package com.sandboxmcp.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Downloads the latest release APK from GitHub Releases, verifies HTTPS transport,
 * SHA-256 digest, package name, non-downgrade versionCode, and matching signing certificate,
 * then installs it via Shizuku (falling back to the standard Android installer).
 */
object AppUpdater {
    private const val LATEST_APK_URL =
        "https://github.com/mamadoubailodiallo7876-png/sandbox-mcp-android/releases/download/latest/app-release.apk"
    private const val LATEST_SHA256_URL =
        "https://github.com/mamadoubailodiallo7876-png/sandbox-mcp-android/releases/download/latest/app-release.apk.sha256"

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
        val dir = context.getExternalFilesDir(null) ?: context.cacheDir
        val apkFile = File(dir, "sandbox_update.apk")
        try {
            onProgress("Vérification empreinte...")
            val expectedSha256 = fetchExpectedSha256().getOrElse {
                return@withContext Result.failure(it)
            }

            onProgress("Téléchargement...")
            if (apkFile.exists()) apkFile.delete()

            val request = Request.Builder()
                .url(LATEST_APK_URL)
                .header("Cache-Control", "no-cache")
                .build()

            val actualSha256 = client.newCall(request).execute().use { response ->
                if (!response.request.url.isHttps) {
                    return@withContext Result.failure(
                        SecurityException("Redirection non HTTPS refusée pour l'APK")
                    )
                }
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
                val digest = MessageDigest.getInstance("SHA-256")

                body.byteStream().use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            digest.update(buffer, 0, read)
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
                digest.digest().joinToString("") { "%02x".format(it) }
            }

            if (!apkFile.exists() || apkFile.length() < 100_000L) {
                apkFile.delete()
                return@withContext Result.failure(IllegalStateException("APK téléchargé invalide"))
            }

            val shaMatches = MessageDigest.isEqual(
                actualSha256.toByteArray(StandardCharsets.UTF_8),
                expectedSha256.toByteArray(StandardCharsets.UTF_8)
            )
            if (!shaMatches) {
                apkFile.delete()
                return@withContext Result.failure(
                    SecurityException("Vérification SHA-256 échouée : APK rejeté")
                )
            }

            onProgress("Vérification signature...")
            verifyApkIntegrity(context, apkFile).onFailure {
                apkFile.delete()
                return@withContext Result.failure(it)
            }

            if (ShizukuBridge.isShellBound()) {
                onProgress("Installation...")
                val quotedPath = SecurityValidators.shellQuote(apkFile.absolutePath)
                val cpRes = ShizukuBridge.exec(
                    "cp $quotedPath /data/local/tmp/sandbox_update.apk && chmod 644 /data/local/tmp/sandbox_update.apk"
                )
                if (cpRes.exitCode != 0) {
                    AppLogs.log("Échec copie MAJ (code ${cpRes.exitCode}) : ${cpRes.stderr}")
                } else {
                    apkFile.delete()
                    val restartFlag = if (SandboxService.isRunning.value) " --ez auto_start true" else ""
                    val installCmd =
                        "rm -f /data/local/tmp/sandbox_update.log && " +
                            "setsid nohup sh -c 'pm install -r /data/local/tmp/sandbox_update.apk > /data/local/tmp/sandbox_update.log 2>&1; " +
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
            apkFile.delete()
            Result.failure(t)
        }
    }

    private fun fetchExpectedSha256(): Result<String> {
        val request = Request.Builder()
            .url(LATEST_SHA256_URL)
            .header("Cache-Control", "no-cache")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.request.url.isHttps) {
                return@use Result.failure(
                    SecurityException("Redirection non HTTPS refusée pour le checksum SHA-256")
                )
            }
            if (!response.isSuccessful) {
                return@use Result.failure(
                    IllegalStateException("Checksum SHA-256 introuvable (HTTP ${response.code})")
                )
            }
            val text = response.body?.string().orEmpty()
            val digest = SecurityValidators.parseSha256Checksum(text)
                ?: return@use Result.failure(
                    SecurityException("Format de checksum SHA-256 invalide")
                )
            Result.success(digest)
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkIntegrity(context: Context, apkFile: File): Result<Unit> {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

        val archiveInfo: PackageInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: return Result.failure(SecurityException("APK téléchargé illisible ou corrompu"))

        if (archiveInfo.packageName != context.packageName) {
            return Result.failure(SecurityException("Nom de package inattendu: ${archiveInfo.packageName}"))
        }

        val currentInfo: PackageInfo = pm.getPackageInfo(context.packageName, flags)
        val archiveVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            archiveInfo.versionCode.toLong()
        }
        val currentVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            currentInfo.longVersionCode
        } else {
            currentInfo.versionCode.toLong()
        }
        if (archiveVersion < currentVersion) {
            return Result.failure(
                SecurityException("Downgrade refusé (version $archiveVersion < $currentVersion)")
            )
        }

        val archiveCerts = extractCertSha256Set(archiveInfo)
        val currentCerts = extractCertSha256Set(currentInfo)
        if (archiveCerts.isEmpty() || currentCerts.isEmpty() || archiveCerts != currentCerts) {
            return Result.failure(
                SecurityException("Signature de l'APK différente de l'application installée")
            )
        }

        return Result.success(Unit)
    }

    @Suppress("DEPRECATION")
    private fun extractCertSha256Set(pkgInfo: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            pkgInfo.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
