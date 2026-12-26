package com.sandboxmcp.app

import android.util.Base64
import androidx.annotation.Keep
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged shell process (UID 2000 / ADB shell).
 * Avoids third-party Kotlin libraries inside Binder calls to stay lightweight and crash-free.
 */
@Keep
class ShellService : IShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun exec(command: String): String {
        val json = JSONObject()
        try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(false)
                .start()

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()

            val stdoutThread = Thread {
                process.inputStream.use { it.copyTo(stdoutBuf) }
            }
            val stderrThread = Thread {
                process.errorStream.use { it.copyTo(stderrBuf) }
            }
            stdoutThread.start()
            stderrThread.start()

            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                stdoutThread.join(500)
                stderrThread.join(500)
                json.put("exitCode", -1)
                json.put("stdout", stdoutBuf.toString(Charsets.UTF_8.name()))
                json.put("stderr", "Command timed out after 15s")
                return json.toString()
            }

            stdoutThread.join(2000)
            stderrThread.join(2000)

            json.put("exitCode", process.exitValue())
            json.put("stdout", stdoutBuf.toString(Charsets.UTF_8.name()))
            json.put("stderr", stderrBuf.toString(Charsets.UTF_8.name()))
        } catch (t: Throwable) {
            json.put("exitCode", -1)
            json.put("stdout", "")
            json.put("stderr", t.message ?: t.javaClass.simpleName)
        }
        return json.toString()
    }

    override fun readTextFile(path: String, maxBytes: Int): String {
        return try {
            val file = File(path)
            if (!file.exists() || !file.canRead()) return ""
            val bytes = file.readBytes()
            if (maxBytes > 0 && bytes.size > maxBytes) {
                String(bytes, 0, maxBytes, Charsets.UTF_8)
            } else {
                String(bytes, Charsets.UTF_8)
            }
        } catch (_: Throwable) {
            ""
        }
    }

    override fun getFileSize(path: String): Long {
        return try {
            val file = File(path)
            if (file.exists() && file.canRead()) file.length() else -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    override fun readFileBase64Chunk(path: String, offset: Long, length: Int): String {
        return try {
            val file = File(path)
            if (!file.exists() || !file.canRead()) return ""
            RandomAccessFile(file, "r").use { raf ->
                if (offset >= raf.length()) return ""
                raf.seek(offset)
                val toRead = minOf(length.toLong(), raf.length() - offset).toInt()
                if (toRead <= 0) return ""
                val buf = ByteArray(toRead)
                var total = 0
                while (total < toRead) {
                    val read = raf.read(buf, total, toRead - total)
                    if (read <= 0) break
                    total += read
                }
                Base64.encodeToString(buf, 0, total, Base64.NO_WRAP)
            }
        } catch (_: Throwable) {
            ""
        }
    }
}
