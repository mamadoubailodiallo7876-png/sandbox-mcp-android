package com.sandboxmcp.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.graphics.PixelFormat
import android.media.ImageReader
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.HandlerThread
import android.os.Looper
import android.util.Base64
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged shell process (UID 2000 / ADB shell).
 * Handles privileged shell commands, background VirtualDisplay creation, and display-scoped UI dumps.
 */
@Keep
class ShellService() : IShellService.Stub() {

    private var serviceContext: Context? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val sessionDisplays = mutableMapOf<Int, VirtualDisplay>()
    private val sessionReaders = mutableMapOf<Int, ImageReader>()
    private var sessionHandlerThread: HandlerThread? = null
    private var sessionHandler: android.os.Handler? = null
    private var uiAutoThread: HandlerThread? = null
    private var persistentUiAutomation: UiAutomation? = null
    private val uiTreeLock = Any()
    
    private class ShellContextWrapper(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"
    }

    @Keep
    constructor(context: Context) : this() {
        serviceContext = context
    }

    override fun destroy() {
        synchronized(uiTreeLock) {
            disconnectPersistentUiAutomation()
        }
        releaseVirtualDisplay()
        sessionDisplays.values.forEach { runCatching { it.release() } }
        sessionDisplays.clear()
        sessionReaders.values.forEach { runCatching { it.close() } }
        sessionReaders.clear()
        sessionHandlerThread?.quitSafely()
        sessionHandlerThread = null
        sessionHandler = null
        exitProcess(0)
    }

    private fun resolveContext(): Context? {
        serviceContext?.let { return it }
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentAt = atClass.getMethod("currentActivityThread").invoke(null)
            (atClass.getMethod("getSystemContext").invoke(currentAt) as? Context).also {
                if (it != null) serviceContext = it
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun createDisplayWithFlags(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?
    ): VirtualDisplay? {
        val ctx = resolveContext() ?: return null
        val shellCtx = ShellContextWrapper(ctx)
        val dm = try {
            val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            ctor.isAccessible = true
            ctor.newInstance(shellCtx)
        } catch (_: Throwable) {
            ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        } ?: return null
        val flagPublic = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        val flagOwnContent = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val flagSupportsTouch = 1 shl 6
        val flagRotatesWithContent = 1 shl 7
        val flagDestroyOnRemoval = 1 shl 8
        val flagTrusted = 1 shl 10
        val flagOwnDisplayGroup = 1 shl 11
        val flagAlwaysUnlocked = 1 shl 12
        val flagTouchFeedbackDisabled = 1 shl 13
        // Android 14+ (API 34+): OWN_FOCUS + STEAL_TOP_FOCUS_DISABLED (both require TRUSTED)
        // keep top focus & IME client bound to display 0 when apps launch or receive input on the virtual display.
        val flagOwnFocus = 1 shl 14
        val flagStealTopFocusDisabled = 1 shl 16

        val baseTrusted = flagPublic or flagOwnContent or flagSupportsTouch or flagRotatesWithContent or flagDestroyOnRemoval or flagTrusted
        val focusIsolated = flagOwnFocus or flagStealTopFocusDisabled

        val flagCandidates = intArrayOf(
            baseTrusted or flagOwnDisplayGroup or flagAlwaysUnlocked or flagTouchFeedbackDisabled or focusIsolated,
            baseTrusted or flagOwnDisplayGroup or flagTouchFeedbackDisabled or focusIsolated,
            baseTrusted or focusIsolated,
            baseTrusted or flagOwnDisplayGroup or flagAlwaysUnlocked or flagTouchFeedbackDisabled,
            baseTrusted or flagOwnDisplayGroup or flagAlwaysUnlocked,
            baseTrusted or flagOwnDisplayGroup,
            baseTrusted,
            flagPublic or flagOwnContent or flagSupportsTouch or flagRotatesWithContent,
            flagPublic or flagOwnContent,
            flagOwnContent
        )

        for (flags in flagCandidates) {
            try {
                val vd = dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
                if (vd != null && vd.display != null && vd.display.displayId > 0) {
                    android.util.Log.i("ShellService", "VD ok id=" + vd.display.displayId + " flags=" + flags)
                    return vd
                }
                vd?.release()
            } catch (t: Throwable) {
                android.util.Log.w("ShellService", "VD failed flags=$flags: ${t.message}")
            }
        }
        return null
    }

    
    private fun setDisplayImePolicyHide(displayId: Int) {
        if (displayId <= 0) return
        try {
            val wmGlobal = Class.forName("android.view.WindowManagerGlobal")
            val iwm = wmGlobal.getMethod("getWindowManagerService").invoke(null) ?: return
            val method = iwm.javaClass.getMethod(
                "setDisplayImePolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            // WindowManager.DISPLAY_IME_POLICY_HIDE = 2:
            // prevents apps on the virtual display from stealing or dismissing display 0's keyboard.
            method.invoke(iwm, displayId, 2)
        } catch (t: Throwable) {
            android.util.Log.w("ShellService", "setDisplayImePolicyHide failed for displayId=$displayId: ${t.message}")
        }
    }

    @Synchronized
    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?
    ): Int {
        releaseVirtualDisplay()
        val targetSurface = surface ?: return -1
        val vd = createDisplayWithFlags(name, width, height, dpi, targetSurface) ?: return -1
        virtualDisplay = vd
        val id = vd.display.displayId
        setDisplayImePolicyHide(id)
        synchronized(uiTreeLock) {
            disconnectPersistentUiAutomation()
        }
        return id
    }

    @Synchronized
    override fun releaseVirtualDisplay() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
            // Ignore release errors
        } finally {
            virtualDisplay = null
            synchronized(uiTreeLock) {
                disconnectPersistentUiAutomation()
            }
        }
    }

    @Synchronized
    override fun createSessionDisplay(name: String, width: Int, height: Int, dpi: Int): Int {
        val handler = sessionHandler ?: run {
            val thread = HandlerThread("SandboxSessionDrain").apply { start() }
            sessionHandlerThread = thread
            android.os.Handler(thread.looper).also { sessionHandler = it }
        }
        val reader = ImageReader.newInstance(width.coerceAtLeast(100), height.coerceAtLeast(100), PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            try {
                r.acquireLatestImage()?.close()
            } catch (_: Throwable) {
            }
        }, handler)
        val vd = createDisplayWithFlags(name, width, height, dpi, reader.surface)
        val id = vd?.display?.displayId ?: -1
        if (id >= 0) {
            sessionDisplays[id] = vd!!
            sessionReaders[id] = reader
            setDisplayImePolicyHide(id)
            synchronized(uiTreeLock) {
                disconnectPersistentUiAutomation()
            }
        } else {
            runCatching { reader.close() }
        }
        return id
    }

    @Synchronized
    override fun releaseSessionDisplay(displayId: Int) {
        try {
            sessionDisplays.remove(displayId)?.release()
            runCatching { sessionReaders.remove(displayId)?.close() }
        } catch (_: Throwable) {
            // Ignore release errors
        }
    }

    private fun wakeDisplayIfNeeded(displayId: Int) {
        val d = virtualDisplay?.display ?: return
        if (d.displayId == displayId && d.state != android.view.Display.STATE_ON) {
            try {
                ProcessBuilder("input", "-d", "$displayId", "keyevent", "224").start().waitFor(2, TimeUnit.SECONDS)
                Thread.sleep(150)
            } catch (_: Throwable) {
            }
        }
    }

    private fun getOrConnectUiAutomation(): UiAutomation {
        persistentUiAutomation?.let { return it }
        val thread = uiAutoThread?.takeIf { it.isAlive } ?: HandlerThread("SandboxUiAuto").apply {
            start()
            uiAutoThread = this
        }
        val connClass = Class.forName("android.app.UiAutomationConnection")
        val iConnClass = Class.forName("android.app.IUiAutomationConnection")
        val conn = connClass.getDeclaredConstructor().newInstance()
        val ctor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, iConnClass)
        ctor.isAccessible = true
        val ua = ctor.newInstance(thread.looper, conn) as UiAutomation

        try {
            UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
                .invoke(ua, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        } catch (_: Throwable) {
            UiAutomation::class.java.getMethod("connect").invoke(ua)
        }

        try {
            val info = ua.serviceInfo
            if (info != null) {
                info.flags = info.flags or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                ua.serviceInfo = info
            }
        } catch (_: Throwable) {
            // Continue with default serviceInfo
        }

        persistentUiAutomation = ua
        return ua
    }

    private fun disconnectPersistentUiAutomation() {
        val ua = persistentUiAutomation
        persistentUiAutomation = null
        if (ua != null) {
            try {
                UiAutomation::class.java.getMethod("disconnect").invoke(ua)
            } catch (_: Throwable) {
            }
        }
        uiAutoThread?.quitSafely()
        uiAutoThread = null
    }

    private fun extractDisplayUi(ua: UiAutomation, displayId: Int): Pair<Int, JSONArray> {
        val windows = ua.windowsOnAllDisplays?.get(displayId).orEmpty()
        val elements = JSONArray()
        val counter = IntArray(1)
        for (win in windows) {
            val root = try {
                win.root
            } catch (_: Throwable) {
                null
            } ?: continue
            try {
                collectNodes(root, elements, counter, 0)
            } finally {
                @Suppress("DEPRECATION")
                try {
                    root.recycle()
                } catch (_: Throwable) {
                }
            }
            if (counter[0] >= MAX_UI_NODES) break
        }
        return windows.size to elements
    }

    override fun dumpUiTreeForDisplay(displayId: Int): String {
        synchronized(uiTreeLock) {
            wakeDisplayIfNeeded(displayId)
            val result = JSONObject()
            result.put("displayId", displayId)
            try {
                var (windowCount, elements) = try {
                    extractDisplayUi(getOrConnectUiAutomation(), displayId)
                } catch (_: Throwable) {
                    disconnectPersistentUiAutomation()
                    extractDisplayUi(getOrConnectUiAutomation(), displayId)
                }

                // If persistent UiAutomation returned empty windows or zero elements
                // (e.g. stale connection after new virtual display creation), reconnect and retry once.
                if (windowCount == 0 || elements.length() == 0) {
                    disconnectPersistentUiAutomation()
                    Thread.sleep(100)
                    val retry = extractDisplayUi(getOrConnectUiAutomation(), displayId)
                    windowCount = retry.first
                    elements = retry.second
                }

                result.put("ok", true)
                result.put("windowCount", windowCount)
                result.put("elements", elements)
            } catch (t: Throwable) {
                disconnectPersistentUiAutomation()
                result.put("ok", false)
                result.put("error", t.message ?: t.javaClass.simpleName)
                result.put("elements", JSONArray())
            }
            return result.toString()
        }
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        out: JSONArray,
        counter: IntArray,
        depth: Int
    ) {
        if (depth > 65 || counter[0] >= MAX_UI_NODES) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val resId = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()
        val cls = node.className?.toString()?.substringAfterLast(".")?.trim().orEmpty()
        val clickable = node.isClickable
        val editable = node.isEditable
        val validBounds = rect.width() > 0 && rect.height() > 0

        if (node.isVisibleToUser && validBounds && (text.isNotEmpty() || desc.isNotEmpty() || clickable || editable)) {
            val item = JSONObject()
            if (text.isNotEmpty()) item.put("text", text)
            if (desc.isNotEmpty()) item.put("contentDesc", desc)
            if (resId.isNotEmpty()) item.put("resourceId", resId)
            if (cls.isNotEmpty()) item.put("class", cls)
            item.put("clickable", clickable)
            if (editable) item.put("editable", true)
            item.put("bounds", "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]")
            item.put("centerX", (rect.left + rect.right) / 2)
            item.put("centerY", (rect.top + rect.bottom) / 2)
            out.put(item)
            counter[0]++
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (counter[0] >= MAX_UI_NODES) break
            val child = node.getChild(i) ?: continue
            try {
                collectNodes(child, out, counter, depth + 1)
            } finally {
                @Suppress("DEPRECATION")
                try {
                    child.recycle()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun readStreamBounded(stream: java.io.InputStream, maxBytes: Int): Pair<String, Boolean> {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var truncated = false
        stream.use { input ->
            while (true) {
                val read = input.read(chunk)
                if (read <= 0) break
                val remaining = maxBytes - out.size()
                if (remaining > 0) {
                    val toWrite = minOf(read, remaining)
                    out.write(chunk, 0, toWrite)
                    if (read > toWrite) {
                        truncated = true
                    }
                } else {
                    truncated = true
                }
            }
        }
        val text = out.toString(Charsets.UTF_8.name())
        return (if (truncated) "$text\n...[truncated]" else text) to truncated
    }

    override fun exec(command: String): String {
        val json = JSONObject()
        try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(false)
                .start()

            var stdoutText = ""
            var stderrText = ""

            val stdoutThread = Thread {
                stdoutText = readStreamBounded(process.inputStream, MAX_EXEC_OUTPUT_BYTES).first
            }
            val stderrThread = Thread {
                stderrText = readStreamBounded(process.errorStream, MAX_EXEC_OUTPUT_BYTES).first
            }
            stdoutThread.start()
            stderrThread.start()

            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                stdoutThread.join(500)
                stderrThread.join(500)
                json.put("exitCode", -1)
                json.put("stdout", stdoutText)
                json.put("stderr", "Command timed out after 15s")
                return json.toString()
            }

            stdoutThread.join(2000)
            stderrThread.join(2000)

            json.put("exitCode", process.exitValue())
            json.put("stdout", stdoutText)
            json.put("stderr", stderrText)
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
            val limit = if (maxBytes > 0) maxBytes else MAX_EXEC_OUTPUT_BYTES
            java.io.FileInputStream(file).use { input ->
                readStreamBounded(input, limit).first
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

    override fun injectMotionEvent(
        displayId: Int,
        action: Int,
        x: Float,
        y: Float,
        downTimeMs: Long,
        eventTimeMs: Long,
    ): Boolean {
        val event = obtainMotionEvent(displayId, action, x, y, downTimeMs, eventTimeMs)
        return try {
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            val setDisplayId = event.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            setDisplayId.invoke(event, displayId)

            val candidateClasses = listOf(
                "android.hardware.input.InputManagerGlobal",
                "android.hardware.input.InputManager"
            )
            for (className in candidateClasses) {
                try {
                    val imClass = Class.forName(className)
                    val im = imClass.getMethod("getInstance").invoke(null) ?: continue
                    val injectMethod = imClass.getMethod(
                        "injectInputEvent",
                        android.view.InputEvent::class.java,
                        Int::class.javaPrimitiveType,
                    )
                    val result = injectMethod.invoke(im, event, 0)
                    if (result is Boolean) {
                        return result
                    }
                } catch (_: Throwable) {
                    // Try next fallback class (Android 14+ uses InputManagerGlobal)
                }
            }
            false
        } catch (t: Throwable) {
            android.util.Log.w("ShellService", "injectMotionEvent failed for displayId=$displayId", t)
            false
        } finally {
            event.recycle()
        }
    }

    private fun obtainMotionEvent(
        displayId: Int,
        action: Int,
        x: Float,
        y: Float,
        downTimeMs: Long,
        eventTimeMs: Long,
    ): android.view.MotionEvent {
        if (displayId > 0) {
            try {
                val props = arrayOf(android.view.MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
                })
                val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    pressure = 1.0f
                    size = 1.0f
                })
                return android.view.MotionEvent.obtain(
                    downTimeMs,
                    eventTimeMs,
                    action,
                    1,
                    props,
                    coords,
                    0,
                    0,
                    1.0f,
                    1.0f,
                    0,
                    0,
                    android.view.InputDevice.SOURCE_TOUCHSCREEN,
                    FLAG_NO_FOCUS_CHANGE
                )
            } catch (_: Throwable) {
                // Fall back to simple MotionEvent.obtain
            }
        }
        return android.view.MotionEvent.obtain(downTimeMs, eventTimeMs, action, x, y, 0)
    }

    companion object {
        private const val MAX_UI_NODES = 400
        private const val MAX_EXEC_OUTPUT_BYTES = 256 * 1024
        private val FLAG_NO_FOCUS_CHANGE: Int = try {
            android.view.MotionEvent::class.java.getField("FLAG_NO_FOCUS_CHANGE").getInt(null)
        } catch (_: Throwable) {
            0x40
        }
    }
}
