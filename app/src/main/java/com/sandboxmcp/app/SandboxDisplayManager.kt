package com.sandboxmcp.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the hidden background VirtualDisplay backed by an ImageReader.
 * Throttles frame copies aggressively when preview is hidden to keep CPU/RAM usage near zero.
 */
object SandboxDisplayManager {
    private const val DISPLAY_NAME = "SandboxMCP_VirtualDisplay"
    private const val MIN_PREVIEW_INTERVAL_MS = 120L

    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private val latestBitmapRef = AtomicReference<Bitmap?>(null)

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
        get() = virtualDisplay != null && _displayId.value >= 0

    @Synchronized
    fun start(context: Context): Int {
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
                val needCopy = when {
                    captureRequested -> true
                    !isPreviewActive -> latestBitmapRef.get() == null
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

                val previous = latestBitmapRef.getAndSet(finalBitmap)
                if (previous != null && previous !== finalBitmap && !previous.isRecycled) {
                    previous.recycle()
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

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        // OWN_CONTENT_ONLY isolates this display's content from the main screen.
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION

        val vd = dm.createVirtualDisplay(
            DISPLAY_NAME,
            width,
            height,
            dpi,
            reader.surface,
            flags
        )
        virtualDisplay = vd

        val id = vd?.display?.displayId ?: -1
        _displayId.value = id
        AppLogs.log("Écran virtuel démarré (displayId=$id, ${width}x${height} @ ${dpi}dpi)")
        return id
    }

    @Synchronized
    fun stop() {
        isPreviewActive = false
        captureRequested = false

        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.close()
        imageReader = null

        handlerThread?.quitSafely()
        handlerThread = null

        val prev = latestBitmapRef.getAndSet(null)
        if (prev != null && !prev.isRecycled) {
            prev.recycle()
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
        val prev = latestBitmapRef.getAndSet(null)
        if (prev != null && !prev.isRecycled) {
            prev.recycle()
        }
        lastCopyTimeMs = 0L
        captureRequested = true
        frameVersion.incrementAndGet()
    }

    fun getLatestBitmapCopy(): Bitmap? {
        val bmp = latestBitmapRef.get() ?: return null
        if (bmp.isRecycled) return null
        return try {
            bmp.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Throwable) {
            null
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
}
