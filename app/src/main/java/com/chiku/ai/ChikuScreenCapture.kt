package com.chiku.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class ChikuScreenCapture(private val context: Context) {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    fun attachProjection(projection: MediaProjection?) {
        releaseProjection()
        mediaProjection = projection
    }

    fun capturePngBytes(width: Int = 720, height: Int = 1280): ByteArray? {
        captureViaMediaProjection(width, height)?.let { return it }
        captureViaRoot()?.let { return it }
        captureViaShellAdb()?.let { return it }
        return null
    }

    private fun captureViaMediaProjection(width: Int, height: Int): ByteArray? {
        val projection = mediaProjection ?: return null
        val density = context.resources.displayMetrics.densityDpi
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "ChikuCapture",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )

        val image = reader.acquireLatestImage() ?: return null
        return image.use { img ->
            val plane = img.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width

            val bitmap = Bitmap.createBitmap(
                width + rowPadding / pixelStride,
                height,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height)
            ByteArrayOutputStream().use { out ->
                cropped.compress(Bitmap.CompressFormat.PNG, 80, out)
                out.toByteArray()
            }
        }
    }

    private fun captureViaRoot(): ByteArray? =
        runCommand(arrayOf("su", "-c", "screencap -p"))

    private fun captureViaShellAdb(): ByteArray? =
        runCommand(arrayOf("sh", "-c", "screencap -p"))

    private fun runCommand(cmd: Array<String>): ByteArray? {
        return try {
            val process = ProcessBuilder(*cmd).start()
            val bytes = process.inputStream.readBytes()
            val finished = process.waitFor(4, TimeUnit.SECONDS)
            if (!finished || process.exitValue() != 0 || bytes.size < 100) return null
            if (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) != null) bytes else null
        } catch (_: Exception) {
            null
        }
    }

    fun releaseProjection() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
    }
}
