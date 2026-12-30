package com.chiku.ai

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        hideStatusBar()

        checkAndPromptApiKey(forceShow = false)

        findViewById<Button>(R.id.btnGrantPerms).setOnClickListener {
            ChikuSystemAccess.grantAllSystemPermissions(this)
            Toast.makeText(this, "Permissions Requested", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnGrantOverlay).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } else {
                Toast.makeText(this, "Overlay already enabled", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnGrantAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnStartAi).setOnClickListener {
            val serviceIntent = Intent(this, ChikuOverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, "Chiku AI Started", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnStopAi).setOnClickListener {
            stopService(Intent(this, ChikuOverlayService::class.java))
            Toast.makeText(this, "Chiku AI Stopped", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnUpdateKey).setOnClickListener {
            checkAndPromptApiKey(forceShow = true)
        }
    }

    private fun hideStatusBar() {
        window.decorView.post {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let { controller ->
                    controller.hide(WindowInsets.Type.statusBars())
                    controller.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.setFlags(
                    WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    WindowManager.LayoutParams.FLAG_FULLSCREEN
                )
            }
        }
    }

    private fun checkAndPromptApiKey(forceShow: Boolean) {
        val prefs = getSharedPreferences(ChikuBrain.PREFS_NAME, MODE_PRIVATE)
        val savedKey = prefs.getString(ChikuBrain.KEY_GEMINI_API, "")?.trim().orEmpty()

        if (savedKey.isEmpty() || forceShow) {
            val input = EditText(this).apply {
                hint = "Paste Gemini API Key"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                setText(savedKey)
                setPadding(48, 36, 48, 36)
            }

            val dialog = AlertDialog.Builder(this)
                .setTitle("Gemini API Key")
                .setMessage("Chiku AI chalane ke liye apni Gemini API key enter karein:")
                .setView(input)
                .setCancelable(savedKey.isNotEmpty())
                .setPositiveButton("Save", null)
                .create()

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val key = input.text.toString().trim()
                    if (key.isNotEmpty()) {
                        prefs.edit().putString(ChikuBrain.KEY_GEMINI_API, key).apply()
                        ChikuOverlayService.instance?.refreshVoiceSettings()
                        Toast.makeText(this, "API Key Saved!", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    } else {
                        Toast.makeText(this, "Key khali nahi ho sakti", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            dialog.show()
        }
    }
}
