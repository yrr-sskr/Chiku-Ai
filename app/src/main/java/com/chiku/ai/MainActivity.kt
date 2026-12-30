package com.chiku.ai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
            hasPermission(Manifest.permission.RECORD_AUDIO)
        val callsOk = results[Manifest.permission.READ_CALL_LOG] == true ||
            hasPermission(Manifest.permission.READ_CALL_LOG)
        val contactsOk = results[Manifest.permission.READ_CONTACTS] == true ||
            hasPermission(Manifest.permission.READ_CONTACTS)

        val recentSummary = if (callsOk && contactsOk) {
            val recentCalls = runCatching {
                ChikuContactsHelper.getRecentCalls(this, limit = 5)
            }.getOrDefault(emptyList())

            if (recentCalls.isEmpty()) {
                "Call log khali hai ya read nahi hua."
            } else {
                "Recent calls (${recentCalls.size}):\n" +
                    recentCalls.joinToString("\n") { "- ${it.resolvedName} (${it.number})" }
            }
        } else {
            "Call log / Contacts permission abhi pending hai."
        }

        statusText.text = buildString {
            appendLine("Mic: ${if (micOk) "ON" else "OFF"}")
            appendLine("Overlay: ${if (Settings.canDrawOverlays(this@MainActivity)) "ON" else "OFF"}")
            appendLine()
            append(recentSummary)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(20), dpToPx(28), dpToPx(20), dpToPx(28))
            setBackgroundColor(Color.parseColor("#111318"))
        }

        val title = TextView(this).apply {
            text = "Chiku AI"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dpToPx(12))
        }

        statusText = TextView(this).apply {
            text = "Permissions grant karke Chiku AI start karo."
            textSize = 14f
            setTextColor(Color.parseColor("#C7CDD8"))
            setPadding(0, 0, 0, dpToPx(20))
        }

        val btnPermissions = makeButton("1. Grant Mic, Contacts & Call Log") {
            requestCorePermissions()
        }

        val btnOverlay = makeButton("2. Enable Overlay Permission") {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else {
                Toast.makeText(this, "Overlay permission already ON hai", Toast.LENGTH_SHORT).show()
            }
        }

        val btnAccessibility = makeButton("3. Enable Accessibility (Optional)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        val btnStart = makeButton("Start Chiku AI") {
            startChikuService()
        }

        val btnStop = makeButton("Stop Chiku AI") {
            stopService(Intent(this, ChikuOverlayService::class.java))
            Toast.makeText(this, "Chiku AI band ho gayi", Toast.LENGTH_SHORT).show()
        }

        container.addView(title)
        container.addView(statusText)
        container.addView(btnPermissions)
        container.addView(btnOverlay)
        container.addView(btnAccessibility)
        container.addView(btnStart)
        container.addView(btnStop)

        setContentView(ScrollView(this).apply { addView(container) })
        requestCorePermissions()
    }

    override fun onResume() {
        super.onResume()
        if (::statusText.isInitialized) {
            val micOk = hasPermission(Manifest.permission.RECORD_AUDIO)
            val overlayOk = Settings.canDrawOverlays(this)
            if (statusText.text.startsWith("Permissions")) {
                statusText.text = "Mic: ${if (micOk) "ON" else "OFF"} | Overlay: ${if (overlayOk) "ON" else "OFF"}"
            }
        }
    }

    private fun requestCorePermissions() {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.READ_CALL_LOG)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        runtimePermissionsLauncher.launch(perms)
    }

    private fun startChikuService() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Pehle Overlay permission ON karo", Toast.LENGTH_SHORT).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            Toast.makeText(this, "Pehle Microphone permission allow karo", Toast.LENGTH_SHORT).show()
            requestCorePermissions()
            return
        }
        val serviceIntent = Intent(this, ChikuOverlayService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
        Toast.makeText(this, "Chiku AI chalu ho gayi", Toast.LENGTH_SHORT).show()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun makeButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpToPx(10)
            }
            setOnClickListener { onClick() }
        }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
