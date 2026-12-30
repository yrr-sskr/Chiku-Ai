package com.chiku.ai

import android.content.Context
import android.graphics.BitmapFactory
import java.io.File
import java.util.concurrent.TimeUnit

object ChikuSystemAccess {

    fun grantAllSystemPermissions(context: Context): Boolean {
        val pkg = context.packageName
        val cmds = listOf(
            "pm grant $pkg android.permission.CAMERA",
            "pm grant $pkg android.permission.RECORD_AUDIO",
            "pm grant $pkg android.permission.READ_MEDIA_IMAGES",
            "pm grant $pkg android.permission.READ_MEDIA_VIDEO",
            "pm grant $pkg android.permission.READ_MEDIA_AUDIO",
            "pm grant $pkg android.permission.READ_EXTERNAL_STORAGE",
            "pm grant $pkg android.permission.WRITE_EXTERNAL_STORAGE",
            "appops set $pkg MANAGE_EXTERNAL_STORAGE allow",
            "appops set $pkg SYSTEM_ALERT_WINDOW allow",
            "appops set $pkg PROJECT_MEDIA allow"
        ).joinToString(" ; ")

        return runSu(cmds)
    }

    // Screen dekhne ke liye (bina baar-baar MediaProjection popup ke)
    fun captureScreenPng(): ByteArray? {
        return try {
            val process = ProcessBuilder("su", "-c", "screencap -p").start()
            val bytes = process.inputStream.readBytes()
            val ok = process.waitFor(4, TimeUnit.SECONDS)
            if (ok && process.exitValue() == 0 && bytes.size > 100 &&
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size) != null
            ) {
                bytes
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    // Files dekhne ke liye (internal storage root se)
    fun listFiles(path: String = "/sdcard"): List<String> {
        val dir = File(path)
        return try {
            dir.listFiles()?.map { "${if (it.isDirectory) "[DIR]" else "[FILE]"} ${it.name}" }
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun runSu(command: String): Boolean {
        return try {
            val p = ProcessBuilder("su", "-c", command).start()
            p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
        } catch (_: Exception) {
            false
        }
    }
}
