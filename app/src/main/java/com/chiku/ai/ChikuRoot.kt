package com.chiku.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
import java.util.concurrent.TimeUnit

object ChikuRoot {

    data class CommandResult(val ok: Boolean, val output: String)

    @Volatile
    private var cachedRoot: Boolean? = null

    private val packageRegex = Regex("^[a-zA-Z0-9._]+$")
    private val componentRegex = Regex("^[a-zA-Z0-9._/\$]+$")
    private val protectedPackages = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.chiku.ai"
    )

    fun isRootAvailable(forceRefresh: Boolean = false): Boolean {
        if (!forceRefresh) {
            cachedRoot?.let { return it }
        }
        val res = runRootCommand("id", timeoutSeconds = 8L)
        val granted = res.ok && res.output.contains("uid=0")
        cachedRoot = granted
        return granted
    }

    fun runRootCommand(command: String, timeoutSeconds: Long = 6L): CommandResult {
        var process: Process? = null
        return try {
            process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()

            val outputBuilder = StringBuilder()
            val readerThread = Thread {
                try {
                    process.inputStream.bufferedReader().use { reader ->
                        val buffer = CharArray(512)
                        var read = reader.read(buffer)
                        while (read != -1) {
                            if (outputBuilder.length < 16_000) {
                                outputBuilder.append(buffer, 0, read)
                            }
                            read = reader.read(buffer)
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                readerThread.join(300L)
                return CommandResult(false, "timeout")
            }

            readerThread.join(500L)
            val exitCode = process.exitValue()
            CommandResult(exitCode == 0, outputBuilder.toString().trim())
        } catch (e: Exception) {
            CommandResult(false, e.message ?: "su failed")
        } finally {
            try {
                process?.destroy()
            } catch (_: Exception) {
            }
        }
    }

    fun autoGrantAllAndEnableAccessibility(context: Context): CommandResult {
        if (!isRootAvailable(forceRefresh = true)) {
            return CommandResult(
                false,
                "Root access nahi mila Boss! Magisk/KernelSU mein Chiku AI ko Superuser allow karo."
            )
        }

        val pkg = context.packageName
        if (!packageRegex.matches(pkg)) {
            return CommandResult(false, "Invalid package name.")
        }

        // Overlay, Mic, Notification & Background whitelist
        runRootCommand("appops set $pkg SYSTEM_ALERT_WINDOW allow")
        runRootCommand("pm grant $pkg android.permission.RECORD_AUDIO")
        runRootCommand("pm grant $pkg android.permission.POST_NOTIFICATIONS")
        runRootCommand("dumpsys deviceidle whitelist +$pkg")
        runRootCommand("cmd appops set $pkg RUN_IN_BACKGROUND allow")

        val accessRes = enableAccessibilityOnly(context)
        return if (accessRes.ok) {
            CommandResult(true, "Root Auto-Setup Done! Overlay, Mic & Accessibility sab ON ho gaye Boss!")
        } else {
            CommandResult(true, "Overlay & Mic ON ho gaye, par Accessibility set karne mein issue aaya.")
        }
    }

    fun enableAccessibilityOnly(context: Context): CommandResult {
        val pkg = context.packageName
        if (!packageRegex.matches(pkg)) return CommandResult(false, "Invalid package")

        val targetComponent = "$pkg/$pkg.ChikuAccessibilityService"
        val shortComponent = "$pkg/.ChikuAccessibilityService"

        val current = runRootCommand("settings get secure enabled_accessibility_services").output
        val services = current
            .takeIf { it.isNotBlank() && it != "null" }
            ?.split(":")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && componentRegex.matches(it) }
            ?.toMutableList()
            ?: mutableListOf()

        if (!services.contains(targetComponent) && !services.contains(shortComponent)) {
            services.add(targetComponent)
        }

        val joined = services.joinToString(":")
        val putList = runRootCommand("settings put secure enabled_accessibility_services '$joined'")
        val putFlag = runRootCommand("settings put secure accessibility_enabled 1")
        return CommandResult(putList.ok && putFlag.ok, "Accessibility enabled")
    }

    fun setWifi(enable: Boolean): CommandResult {
        val state = if (enable) "enable" else "disable"
        return runRootCommand("svc wifi $state")
    }

    fun setMobileData(enable: Boolean): CommandResult {
        val state = if (enable) "enable" else "disable"
        return runRootCommand("svc data $state")
    }

    fun setBluetooth(enable: Boolean): CommandResult {
        val cmd = if (enable) {
            "svc bluetooth enable || cmd bluetooth_manager enable"
        } else {
            "svc bluetooth disable || cmd bluetooth_manager disable"
        }
        return runRootCommand(cmd)
    }

    fun setAirplaneMode(enable: Boolean): CommandResult {
        val mode = if (enable) "enable" else "disable"
        val flag = if (enable) 1 else 0
        val boolVal = if (enable) "true" else "false"
        return runRootCommand(
            "cmd connectivity airplane-mode $mode || (settings put global airplane_mode_on $flag && am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $boolVal)"
        )
    }

    fun setBrightnessPercent(percent: Int): CommandResult {
        val safePct = percent.coerceIn(1, 100)
        val value = (safePct * 255 / 100).coerceIn(2, 255)
        return runRootCommand("settings put system screen_brightness_mode 0 && settings put system screen_brightness $value")
    }

    fun forceStopPackage(pkg: String): CommandResult {
        if (!packageRegex.matches(pkg)) return CommandResult(false, "Invalid package name")
        if (protectedPackages.contains(pkg)) {
            return CommandResult(false, "Is system app ko band karna safe nahi hai Boss!")
        }
        return runRootCommand("am force-stop $pkg")
    }

    fun keyEvent(code: Int): CommandResult {
        val safeCode = code.coerceIn(1, 300)
        return runRootCommand("input keyevent $safeCode")
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 300): CommandResult {
        val ms = durationMs.coerceIn(80, 1500)
        return runRootCommand("input swipe $x1 $y1 $x2 $y2 $ms")
    }

    fun tap(x: Int, y: Int): CommandResult {
        return runRootCommand("input tap $x $y")
    }

    fun expandNotifications(): CommandResult {
        return runRootCommand("cmd statusbar expand-notifications")
    }

    fun expandQuickSettings(): CommandResult {
        return runRootCommand("cmd statusbar expand-settings")
    }

    fun lockScreen(): CommandResult {
        // Keyevent 223 = SLEEP (never accidentally wakes screen like toggle key 26)
        return keyEvent(223)
    }

    fun takeScreenshot(context: Context): CommandResult {
        val fileName = "chiku_shot_${System.currentTimeMillis()}.png"
        val path = "/sdcard/Pictures/$fileName"
        val res = runRootCommand("mkdir -p /sdcard/Pictures && screencap -p $path", timeoutSeconds = 10L)
        if (res.ok) {
            try {
                @Suppress("DEPRECATION")
                val scanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(File(path)))
                context.sendBroadcast(scanIntent)
            } catch (_: Exception) {
            }
            return CommandResult(true, "Screenshot save ho gaya Pictures/$fileName mein Boss!")
        }
        return CommandResult(false, "Screenshot fail hua Boss.")
    }

    fun rebootDevice(mode: String = "normal"): CommandResult {
        val cmd = if (mode.equals("recovery", ignoreCase = true)) "reboot recovery" else "reboot"
        return runRootCommand(cmd)
    }
}
