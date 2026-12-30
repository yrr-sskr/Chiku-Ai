package com.chiku.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.TimeUnit

object ChikuSystemAccess {

    fun grantAllSystemPermissions(context: Context): Boolean {
        val pkg = context.packageName
        val cmds = mutableListOf<String>()

        // Sirf wahi permissions grant karo jo pehle se granted NAHI hain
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

        // CRITICAL FIX: Agar MANAGE_EXTERNAL_STORAGE pehle se allow hai to dubara set mat karo
        // warna Android running app ko "MANAGE_EXTERNAL_STORAGE changed" bolkar kill kar deta hai!
        val hasAllFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        if (!hasAllFiles) {
            cmds.add("appops set $pkg MANAGE_EXTERNAL_STORAGE allow")
        }

        // Overlay permission agar pehle se nahi hai tabhi set karo
        if (!Settings.canDrawOverlays(context)) {
            cmds.add("appops set $pkg SYSTEM_ALERT_WINDOW allow")
        }

        if (cmds.isEmpty()) {
            return true
        }

        return runSu(cmds.joinToString(" ; "))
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
