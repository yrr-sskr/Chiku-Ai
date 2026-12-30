package com.chiku.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.TimeUnit

object ChikuSystemAccess {

    fun grantAllSystemPermissions(context: Context): Boolean {
        val pkg = context.packageName
        val cmds = mutableListOf<String>()

        val runtimePerms = listOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )

        for (perm in runtimePerms) {
            if (ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED) {
                cmds.add("pm grant $pkg $perm")
            }
        }

        // MANAGE_EXTERNAL_STORAGE yahan se permanently hata diya gaya hai
        // kyunki ise touch karte hi Android running app ko kill kar deta hai.

        if (!Settings.canDrawOverlays(context)) {
            cmds.add("appops set $pkg SYSTEM_ALERT_WINDOW allow")
        }

        if (cmds.isEmpty()) {
            return true
        }

        return runSu(cmds.joinToString(" ; "))
    }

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
