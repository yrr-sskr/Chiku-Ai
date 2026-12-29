package com.chiku.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var overlayStatusText: TextView
    private lateinit var micStatusText: TextView
    private lateinit var accessStatusText: TextView
    private lateinit var testReplyText: TextView
    private val reqCodeMic = 101
    private val reqCodeNotif = 102

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#080D1A"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(36), dp(20), dp(36))
        }

        val avatarPreview = ImageView(this).apply {
            try {
                assets.open("chiku_avatar.png").use { setImageBitmap(BitmapFactory.decodeStream(it)) }
            } catch (e: Exception) {
                setImageResource(android.R.drawable.sym_def_app_icon)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(avatarPreview, LinearLayout.LayoutParams(dp(110), dp(130)))

        val title = TextView(this).apply {
            text = "Chiku AI"
            setTextColor(Color.parseColor("#E0F2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        root.addView(title, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        val subtitle = TextView(this).apply {
            text = "Voice • Chat • Animated Floating Assistant"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
        }
        root.addView(subtitle, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(18) })

        // Card 1: Start / Stop & Permissions
        val controlCard = createCard()
        overlayStatusText = createStatusLine()
        micStatusText = createStatusLine()
        accessStatusText = createStatusLine()
        val btnStart = createStyledButton("Start Chiku AI", "#0284C7") { checkPermissionsAndStart() }
        val btnStop = createStyledButton("Stop Chiku AI", "#334155") {
            stopService(Intent(this, ChikuOverlayService::class.java))
            Toast.makeText(this, "Chiku AI Stopped", Toast.LENGTH_SHORT).show()
        }
        val btnAccess = createStyledButton("Enable Accessibility (Back/Home/Scroll)", "#1E3A5F") {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, "Settings open nahi hui", Toast.LENGTH_SHORT).show()
            }
        }
        controlCard.addView(overlayStatusText)
        controlCard.addView(micStatusText)
        controlCard.addView(accessStatusText)
        controlCard.addView(btnStart, fullWidthButtonParams(dp(10)))
        controlCard.addView(btnStop, fullWidthButtonParams(dp(8)))
        controlCard.addView(btnAccess, fullWidthButtonParams(dp(8)))
        root.addView(controlCard, cardParams())

        // Card 2: In-App Instant Test Chat
        val chatCard = createCard()
        chatCard.addView(createSectionHeader("Instant Test Chat (Yahin Try Karo)"))
        val testInput = EditText(this).apply {
            hint = "Example: Hello, time kya hua, 25 + 40, Taj Mahal kya hai"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = createInputBackground()
        }
        testReplyText = TextView(this).apply {
            text = "Chiku ka jawab yahan dikhega..."
            setTextColor(Color.parseColor("#BAE6FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#0B1528"))
            }
        }
        val btnTestSend = createStyledButton("Ask Chiku", "#0EA5E9") {
            val query = testInput.text.toString().trim()
            if (query.isEmpty()) return@createStyledButton
            testReplyText.text = "Soch rahi hoon... ✨"
            activityScope.launch {
                val reply = ChikuBrain.processQuery(this@MainActivity, query)
                testReplyText.text = "Chiku: $reply"
            }
        }
        chatCard.addView(testInput, fullWidthButtonParams(dp(8)))
        chatCard.addView(btnTestSend, fullWidthButtonParams(dp(8)))
        chatCard.addView(testReplyText, fullWidthButtonParams(dp(8)))
        root.addView(chatCard, cardParams())

        // Card 3: Voice Language
        val langCard = createCard()
        langCard.addView(createSectionHeader("Voice Recognition Language"))
        val radioGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val currentLang = prefs.getString(ChikuBrain.KEY_VOICE_LANG, "en-IN") ?: "en-IN"
        val rbHinglish = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Hinglish / English"
            setTextColor(Color.WHITE)
        }
        val rbHindi = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Hindi (हिंदी)"
            setTextColor(Color.WHITE)
        }
        radioGroup.addView(rbHinglish)
        radioGroup.addView(rbHindi)
        radioGroup.check(if (currentLang == "hi-IN") rbHindi.id else rbHinglish.id)
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val selected = if (checkedId == rbHindi.id) "hi-IN" else "en-IN"
            prefs.edit().putString(ChikuBrain.KEY_VOICE_LANG, selected).apply()
            Toast.makeText(this, "Voice language updated!", Toast.LENGTH_SHORT).show()
        }
        langCard.addView(radioGroup, fullWidthButtonParams(dp(6)))
        root.addView(langCard, cardParams())

        // Card 4: Optional Gemini API Key
        val keyCard = createCard()
        keyCard.addView(createSectionHeader("Optional: Gemini API Key (Full AI Chat)"))
        val keyHint = TextView(this).apply {
            text = "Bina key ke bhi Offline Commands + Wikipedia/DuckDuckGo chalega. Full AI answers ke liye free Google AI Studio key daal sakte ho."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        val keyInput = EditText(this).apply {
            hint = "Paste Gemini API Key here..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString(ChikuBrain.KEY_GEMINI_API, ""))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = createInputBackground()
        }
        val keyBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSaveKey = createStyledButton("Save Key", "#0891B2") {
            val k = keyInput.text.toString().trim()
            prefs.edit().putString(ChikuBrain.KEY_GEMINI_API, k).apply()
            ChikuBrain.clearHistory()
            Toast.makeText(
                this,
                if (k.isEmpty()) "Key cleared — Free Offline/Wiki mode active" else "Gemini Key Saved!",
                Toast.LENGTH_SHORT
            ).show()
        }
        val btnClearKey = createStyledButton("Clear", "#475569") {
            keyInput.setText("")
            prefs.edit().remove(ChikuBrain.KEY_GEMINI_API).apply()
            ChikuBrain.clearHistory()
            Toast.makeText(this, "API Key Removed", Toast.LENGTH_SHORT).show()
        }
        keyBtnRow.addView(btnSaveKey, LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) })
        keyBtnRow.addView(btnClearKey, LinearLayout.LayoutParams(0, dp(42), 0.6f))
        keyCard.addView(keyHint, fullWidthButtonParams(dp(4)))
        keyCard.addView(keyInput, fullWidthButtonParams(dp(8)))
        keyCard.addView(keyBtnRow, fullWidthButtonParams(dp(8)))
        root.addView(keyCard, cardParams())

        scroll.addView(root)
        setContentView(scroll)
        updatePermissionStatuses()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatuses()
    }

    private fun updatePermissionStatuses() {
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val hasAccess = isAccessibilityEnabled()

        overlayStatusText.text = if (hasOverlay) "● Overlay Permission: ON" else "○ Overlay Permission: OFF"
        overlayStatusText.setTextColor(Color.parseColor(if (hasOverlay) "#34D399" else "#FB7185"))
        micStatusText.text = if (hasMic) "● Microphone Permission: ON" else "○ Microphone Permission: OFF"
        micStatusText.setTextColor(Color.parseColor(if (hasMic) "#34D399" else "#FB7185"))
        accessStatusText.text = if (hasAccess) "● Accessibility Control: ON" else "○ Accessibility Control: OFF (Optional)"
        accessStatusText.setTextColor(Color.parseColor(if (hasAccess) "#34D399" else "#FBBF24"))
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains(packageName) &&
            enabled.contains(ChikuAccessibilityService::class.java.simpleName)
    }

    private fun checkPermissionsAndStart() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            Toast.makeText(this, "Allow 'Display over other apps' first!", Toast.LENGTH_LONG).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), reqCodeMic)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), reqCodeNotif)
        }
        startChikuService()
    }

    private fun startChikuService() {
        val serviceIntent = Intent(this, ChikuOverlayService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, "Chiku AI Started! Tap Chiku on screen.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Start failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updatePermissionStatuses()
        if (requestCode == reqCodeMic && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startChikuService()
        }
    }

    private fun createCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor("#111B30"))
            setStroke(dp(1), Color.parseColor("#3338BDF8"))
        }
    }

    private fun cardParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(14) }

    private fun createSectionHeader(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#E0F2FE"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun createStatusLine() = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun createInputBackground() = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(12).toFloat()
        setColor(Color.parseColor("#0B1528"))
        setStroke(dp(1), Color.parseColor("#5538BDF8"))
    }

    private fun createStyledButton(label: String, colorHex: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        backgroundTintList = null
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor(colorHex))
        }
        setOnClickListener { onClick() }
    }

    private fun fullWidthButtonParams(topMargin: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { this.topMargin = topMargin }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    override fun onDestroy() {
        activityScope.cancel()
        super.onDestroy()
    }
}
