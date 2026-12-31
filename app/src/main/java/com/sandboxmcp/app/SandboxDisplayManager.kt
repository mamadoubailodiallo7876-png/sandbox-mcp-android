package com.sandboxmcp.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the hidden background VirtualDisplay backed by an ImageReader.
 * Prefers creating a privileged PUBLIC/OWN_CONTENT_ONLY VirtualDisplay via Shizuku ShellService
 * so third-party apps launch strictly on the virtual display without taking over the main screen.
 */
object SandboxDisplayManager {
    private const val DISPLAY_NAME = "SandboxMCP_VirtualDisplay"
    private const val MIN_PREVIEW_INTERVAL_MS = 120L
    private const val MIN_ACTIVE_MCP_COPY_INTERVAL_MS = 600L
    private const val MIN_IDLE_BACKGROUND_COPY_INTERVAL_MS = 2500L

    private var appContext: Context? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private val latestBitmapRef = AtomicReference<Bitmap?>(null)
    private val bitmapLock = Any()

    @Volatile
    private var isPrivilegedDisplay: Boolean = false

    @Volatile
    var isPreviewActive: Boolean = false

    @Volatile
    private var captureRequested: Boolean = false

    @Volatile
    private var lastCopyTimeMs: Long = 0L

    val frameVersion = AtomicLong(0L)

    private val _displayId = MutableStateFlow(-1)
    val displayId: StateFlow<Int> = _displayId.asStateFlow()

    val isRunning: Boolean
        get() = (virtualDisplay != null || isPrivilegedDisplay) && _displayId.value >= 0

    @Synchronized
    fun start(context: Context): Int {
        appContext = context.applicationContext
        if (isRunning) return _displayId.value

        val width = AppConfig.getDisplayWidth(context)
        val height = AppConfig.getDisplayHeight(context)
        val dpi = AppConfig.getDisplayDpi(context)

        lastCopyTimeMs = 0L
        captureRequested = true
        frameVersion.set(0L)

        val thread = HandlerThread("SandboxImageReader").apply { start() }
        handlerThread = thread
        val handler = Handler(thread.looper)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val now = SystemClock.uptimeMillis()
                val bgInterval = if (McpServer.activePackages.value.isNotEmpty()) {
                    MIN_ACTIVE_MCP_COPY_INTERVAL_MS
                } else {
                    MIN_IDLE_BACKGROUND_COPY_INTERVAL_MS
                }
                val needCopy = when {
                    captureRequested -> true
                    !isPreviewActive -> latestBitmapRef.get() == null || (now - lastCopyTimeMs) >= bgInterval
                    else -> (now - lastCopyTimeMs) >= MIN_PREVIEW_INTERVAL_MS
                }
                if (!needCopy) {
                    return@setOnImageAvailableListener
                }

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width

                val tempBitmap = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                tempBitmap.copyPixelsFromBuffer(buffer)

                val finalBitmap = if (rowPadding == 0) {
                    tempBitmap
                } else {
                    val cropped = Bitmap.createBitmap(tempBitmap, 0, 0, image.width, image.height)
                    tempBitmap.recycle()
                    cropped
                }

                synchronized(bitmapLock) {
                    val previous = latestBitmapRef.getAndSet(finalBitmap)
                    if (previous != null && previous !== finalBitmap && !previous.isRecycled) {
                        previous.recycle()
                    }
                }
                lastCopyTimeMs = now
                captureRequested = false
                frameVersion.incrementAndGet()
            } catch (_: Throwable) {
                // Ignore transient frame copy errors during display teardown
            } finally {
                image.close()
            }
        }, handler)
        imageReader = reader

        // 1. Try privileged VirtualDisplay via Shizuku ShellService (PUBLIC + OWN_CONTENT_ONLY)
        val privilegedId = ShizukuBridge.createPrivilegedVirtualDisplay(
            DISPLAY_NAME,
            width,
            height,
            dpi,
            reader.surface
        )
        if (privilegedId > 0) {
            isPrivilegedDisplay = true
            virtualDisplay = null
            _displayId.value = privilegedId
            AppLogs.log("Écran virtuel privilégié démarré (displayId=$privilegedId, ${width}x${height} @ ${dpi}dpi)")
            return privilegedId
        }

        // 2. Fallback to local DisplayManager (will auto-upgrade once ShellService connects)
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val vd = dm.createVirtualDisplay(
            DISPLAY_NAME,
            width,
            height,
            dpi,
            reader.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        )
        virtualDisplay = vd
        isPrivilegedDisplay = false

        val id = vd?.display?.displayId ?: -1
        _displayId.value = id
        AppLogs.log("Écran virtuel démarré (displayId=$id, ${width}x${height} @ ${dpi}dpi)")
        return id
    }

    @Synchronized
    fun upgradeToPrivilegedIfNeeded() {
        if (!isRunning || isPrivilegedDisplay) return
        val ctx = appContext ?: return
        val reader = imageReader ?: return
        if (!ShizukuBridge.isShellBound()) return

        val width = AppConfig.getDisplayWidth(ctx)
        val height = AppConfig.getDisplayHeight(ctx)
        val dpi = AppConfig.getDisplayDpi(ctx)

        val privilegedId = ShizukuBridge.createPrivilegedVirtualDisplay(
            DISPLAY_NAME,
            width,
            height,
            dpi,
            reader.surface
        )
        if (privilegedId > 0) {
            virtualDisplay?.release()
            virtualDisplay = null
            isPrivilegedDisplay = true
            _displayId.value = privilegedId
            clearLatestFrame()
            AppLogs.log("Écran virtuel passé en mode privilégié (displayId=$privilegedId)")
        }
    }

    @Synchronized
    fun stop() {
        isPreviewActive = false
        captureRequested = false

        if (isPrivilegedDisplay) {
            ShizukuBridge.releasePrivilegedVirtualDisplay()
            isPrivilegedDisplay = false
        }

        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.close()
        imageReader = null

        handlerThread?.quitSafely()
        handlerThread = null

        synchronized(bitmapLock) {
            val prev = latestBitmapRef.getAndSet(null)
            if (prev != null && !prev.isRecycled) {
                prev.recycle()
            }
        }
        frameVersion.set(0L)

        if (_displayId.value != -1) {
            AppLogs.log("Écran virtuel arrêté (displayId=${_displayId.value})")
        }
        _displayId.value = -1
    }

    fun requestImmediateFrame() {
        captureRequested = true
    }

    fun clearLatestFrame() {
        synchronized(bitmapLock) {
            val prev = latestBitmapRef.getAndSet(null)
            if (prev != null && !prev.isRecycled) {
                prev.recycle()
            }
        }
        lastCopyTimeMs = 0L
        captureRequested = true
        frameVersion.incrementAndGet()
    }

    fun getLatestBitmapCopy(): Bitmap? {
        synchronized(bitmapLock) {
            val bmp = latestBitmapRef.get() ?: return null
            if (bmp.isRecycled) return null
            return try {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun capturePngBase64(quality: Int = 85): String? {
        captureRequested = true
        val bmp = getLatestBitmapCopy() ?: return null
        return try {
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, quality, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }
        } catch (_: Throwable) {
            null
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Requests a fresh frame from the virtual display and returns (base64Jpeg, width, height),
     * or null if no non-blank frame is available.
     */
    suspend fun captureFreshJpegBase64(
        quality: Int = 78,
        timeoutMs: Long = 350L
    ): Triple<String, Int, Int>? {
        val prevVersion = frameVersion.get()
        captureRequested = true
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (frameVersion.get() == prevVersion && SystemClock.uptimeMillis() < deadline) {
            delay(25)
        }
        val bmp = getLatestBitmapCopy() ?: return null
        return try {
            if (isMostlyBlack(bmp)) return null
            val w = bmp.width
            val h = bmp.height
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
                Triple(Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP), w, h)
            }
        } catch (_: Throwable) {
            null
        } finally {
            bmp.recycle()
        }
    }

    private fun isMostlyBlack(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return true
        val steps = 6
        for (i in 1 until steps) {
            for (j in 1 until steps) {
                val px = bmp.getPixel(w * i / steps, h * j / steps)
                if (Color.red(px) > 6 || Color.green(px) > 6 || Color.blue(px) > 6) {
                    return false
                }
            }
        }
        return true
    }
}
