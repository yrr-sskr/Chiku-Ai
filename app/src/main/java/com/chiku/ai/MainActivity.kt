package com.chiku.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var rootStatusText: TextView
    private lateinit var overlayStatusText: TextView
    private lateinit var micStatusText: TextView
    private lateinit var accessStatusText: TextView
    private lateinit var testReplyText: TextView

    private var testTts: TextToSpeech? = null
    private var triedDefaultTestTts = false
    private var pendingLocalTestSpeech: String? = null
    private var testMediaPlayer: MediaPlayer? = null
    private var testWavFile: File? = null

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
            setPadding(dp(20), dp(34), dp(20), dp(36))
        }

        // Avatar Preview Header
        val avatarPreview = ImageView(this).apply {
            try {
                assets.open("chiku_avatar.png").use { setImageBitmap(BitmapFactory.decodeStream(it)) }
            } catch (_: Exception) {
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
            text = "Free Roam • Realistic AI Voice • Permanent Live Mic"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.CENTER
        }
        root.addView(subtitle, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(16) })

        // Card 1: Live Hybrid Status & Main Controls
        val controlCard = createCard()
        rootStatusText = createStatusLine()
        overlayStatusText = createStatusLine()
        micStatusText = createStatusLine()
        accessStatusText = createStatusLine()

        lateinit var btnRootSetup: Button
        btnRootSetup = createStyledButton("⚡ Root 1-Tap Auto-Setup (All Permissions)", "#7C3AED") {
            btnRootSetup.isEnabled = false
            btnRootSetup.text = "Setting up via Root..."
            activityScope.launch {
                val res = withContext(Dispatchers.IO) {
                    ChikuRoot.autoGrantAllAndEnableAccessibility(this@MainActivity)
                }
                if (isDestroyed || isFinishing) return@launch
                Toast.makeText(this@MainActivity, res.output, Toast.LENGTH_LONG).show()
                delay(650L)
                if (isDestroyed || isFinishing) return@launch
                btnRootSetup.isEnabled = true
                btnRootSetup.text = "⚡ Root 1-Tap Auto-Setup (All Permissions)"
                updatePermissionStatuses(refreshRoot = false)
            }
        }

        val btnStart = createStyledButton("Start Chiku AI (Roaming + LIVE Mic)", "#0284C7") {
            checkPermissionsAndStart()
        }
        val btnStop = createStyledButton("Stop Chiku AI", "#334155") {
            stopService(Intent(this, ChikuOverlayService::class.java))
            Toast.makeText(this, "Chiku AI Stopped", Toast.LENGTH_SHORT).show()
        }
        val btnTestVoice = createStyledButton("🔊 Test Realistic Voice", "#0D9488") {
            testChikuVoice()
        }

        val isRoamingOn = prefs.getBoolean(ChikuBrain.KEY_ROAMING_ENABLED, true)
        lateinit var btnRoamToggle: Button
        btnRoamToggle = createStyledButton(
            if (isRoamingOn) "🚶 Screen Roaming: ON" else "🚶 Screen Roaming: OFF",
            if (isRoamingOn) "#0F766E" else "#475569"
        ) {
            val next = !prefs.getBoolean(ChikuBrain.KEY_ROAMING_ENABLED, true)
            prefs.edit().putBoolean(ChikuBrain.KEY_ROAMING_ENABLED, next).apply()
            btnRoamToggle.text = if (next) "🚶 Screen Roaming: ON" else "🚶 Screen Roaming: OFF"
            btnRoamToggle.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor(if (next) "#0F766E" else "#475569"))
            }
            ChikuOverlayService.instance?.refreshRoamingSetting()
        }

        val btnAccess = createStyledButton("Enable Accessibility Manually", "#1E3A5F") {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Settings open nahi hui", Toast.LENGTH_SHORT).show()
            }
        }

        controlCard.addView(rootStatusText)
        controlCard.addView(overlayStatusText)
        controlCard.addView(micStatusText)
        controlCard.addView(accessStatusText)
        controlCard.addView(btnRootSetup, fullWidthButtonParams(dp(10)))
        controlCard.addView(btnStart, fullWidthButtonParams(dp(8)))
        controlCard.addView(btnRoamToggle, fullWidthButtonParams(dp(8)))
        controlCard.addView(btnTestVoice, fullWidthButtonParams(dp(8)))
        controlCard.addView(btnStop, fullWidthButtonParams(dp(8)))
        controlCard.addView(btnAccess, fullWidthButtonParams(dp(8)))
        root.addView(controlCard, cardParams())

        // Card 2: Realistic Human Voice Picker
        val voiceCard = createCard()
        voiceCard.addView(createSectionHeader("Realistic Voice Settings (No Cartoon Voice)"))

        val modeHint = TextView(this).apply {
            text = "Gemini API Key hone par 'Real AI Voice' insaan jaisi natural Hindi/Hinglish bolegi. Offline hone par Google HD local voice (natural pitch 0.96) chalegi."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        voiceCard.addView(modeHint, fullWidthButtonParams(dp(4)))

        val voiceModeGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbAiVoice = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Real AI Voice (HD)"
            setTextColor(Color.WHITE)
        }
        val rbLocalVoice = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Phone Voice (HD)"
            setTextColor(Color.WHITE)
        }
        voiceModeGroup.addView(rbAiVoice)
        voiceModeGroup.addView(rbLocalVoice)
        val useAiDefault = prefs.getBoolean(ChikuBrain.KEY_AI_VOICE_ENABLED, true)
        voiceModeGroup.check(if (useAiDefault) rbAiVoice.id else rbLocalVoice.id)
        voiceModeGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.edit().putBoolean(ChikuBrain.KEY_AI_VOICE_ENABLED, checkedId == rbAiVoice.id).apply()
            ChikuOverlayService.instance?.refreshVoiceSettings()
        }
        voiceCard.addView(voiceModeGroup, fullWidthButtonParams(dp(6)))

        val speakerLabel = TextView(this).apply {
            text = "AI Voice Character:"
            setTextColor(Color.parseColor("#BAE6FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        voiceCard.addView(speakerLabel, fullWidthButtonParams(dp(6)))

        val speakerGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val currentSpeaker = prefs.getString(ChikuBrain.KEY_AI_VOICE_NAME, "Aoede") ?: "Aoede"
        val speakers = listOf("Aoede", "Kore", "Leda", "Zephyr")
        val speakerButtons = speakers.map { name ->
            RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            }.also { speakerGroup.addView(it) }
        }
        val checkedSpeakerIdx = speakers.indexOf(currentSpeaker).coerceAtLeast(0)
        speakerGroup.check(speakerButtons[checkedSpeakerIdx].id)
        speakerGroup.setOnCheckedChangeListener { _, checkedId ->
            val picked = speakerButtons.firstOrNull { it.id == checkedId }?.text?.toString() ?: "Aoede"
            prefs.edit().putString(ChikuBrain.KEY_AI_VOICE_NAME, picked).apply()
            Toast.makeText(this, "Voice set: $picked", Toast.LENGTH_SHORT).show()
        }
        voiceCard.addView(speakerGroup, fullWidthButtonParams(dp(2)))

        val btnDownloadHdVoice = createStyledButton("Download Offline HD Voice Data", "#1E3A5F") {
            try {
                startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            } catch (_: Exception) {
                Toast.makeText(this, "TTS settings open nahi hui", Toast.LENGTH_SHORT).show()
            }
        }
        voiceCard.addView(btnDownloadHdVoice, fullWidthButtonParams(dp(8)))
        root.addView(voiceCard, cardParams())

        // Card 3: In-App Instant Test Chat
        val chatCard = createCard()
        chatCard.addView(createSectionHeader("Instant Test Chat (Yahin Try Karo)"))
        val testInput = EditText(this).apply {
            hint = "Example: wifi off, brightness 40%, torch on, youtube kholo"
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
                if (isDestroyed || isFinishing) return@launch
                testReplyText.text = "Chiku: $reply"
            }
        }
        chatCard.addView(testInput, fullWidthButtonParams(dp(8)))
        chatCard.addView(btnTestSend, fullWidthButtonParams(dp(8)))
        chatCard.addView(testReplyText, fullWidthButtonParams(dp(8)))
        root.addView(chatCard, cardParams())

        // Card 4: Voice Language
        val langCard = createCard()
        langCard.addView(createSectionHeader("Voice Language"))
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
            ChikuOverlayService.instance?.refreshVoiceSettings()
            Toast.makeText(this, "Voice language updated!", Toast.LENGTH_SHORT).show()
        }
        langCard.addView(radioGroup, fullWidthButtonParams(dp(6)))
        root.addView(langCard, cardParams())

        // Card 5: Gemini API Key (Enables Permanent Mic + Real AI Voice + Smart Control)
        val keyCard = createCard()
        keyCard.addView(createSectionHeader("Gemini API Key (Permanent Mic + Real Voice)"))
        val keyHint = TextView(this).apply {
            text = "API key save karne se 3 cheezein unlock hoti hain: Permanent always-on mic (bina beep), Real human-like AI voice, aur smart multi-step phone control."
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
            ChikuOverlayService.instance?.refreshVoiceSettings()
            Toast.makeText(
                this,
                if (k.isEmpty()) "Key cleared — Local HD fallback active" else "Gemini Key Saved! Permanent Mic + Real Voice ready!",
                Toast.LENGTH_SHORT
            ).show()
        }
        val btnClearKey = createStyledButton("Clear", "#475569") {
            keyInput.setText("")
            prefs.edit().remove(ChikuBrain.KEY_GEMINI_API).apply()
            ChikuBrain.clearHistory()
            ChikuOverlayService.instance?.refreshVoiceSettings()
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
        updatePermissionStatuses(refreshRoot = false)
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatuses(refreshRoot = false)
    }

    private fun updatePermissionStatuses(refreshRoot: Boolean) {
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val isSettingOn = isAccessibilityEnabled()
        val isConnected = ChikuAccessibilityService.instance != null

        overlayStatusText.text = if (hasOverlay) "● Overlay Permission: ON" else "○ Overlay Permission: OFF"
        overlayStatusText.setTextColor(Color.parseColor(if (hasOverlay) "#34D399" else "#FB7185"))
        micStatusText.text = if (hasMic) "● Microphone Permission: ON" else "○ Microphone Permission: OFF"
        micStatusText.setTextColor(Color.parseColor(if (hasMic) "#34D399" else "#FB7185"))

        when {
            isConnected -> {
                accessStatusText.text = "● Accessibility (Screen Read/Click): CONNECTED"
                accessStatusText.setTextColor(Color.parseColor("#34D399"))
            }
            isSettingOn -> {
                accessStatusText.text = "◐ Accessibility: Binding... (1-2s ruko ya dubara ON karo)"
                accessStatusText.setTextColor(Color.parseColor("#FBBF24"))
            }
            else -> {
                accessStatusText.text = "○ Accessibility (Screen Read/Click): OFF"
                accessStatusText.setTextColor(Color.parseColor("#FB7185"))
            }
        }

        rootStatusText.text = "◐ Root Access: Checking..."
        rootStatusText.setTextColor(Color.parseColor("#FBBF24"))
        activityScope.launch {
            val hasRoot = withContext(Dispatchers.IO) {
                ChikuRoot.isRootAvailable(forceRefresh = refreshRoot)
            }
            if (isDestroyed || isFinishing) return@launch
            if (hasRoot) {
                rootStatusText.text = "● Root Access (Magisk/KernelSU): GRANTED"
                rootStatusText.setTextColor(Color.parseColor("#34D399"))
            } else {
                rootStatusText.text = "○ Root Access: NOT GRANTED (Magisk allow karo)"
                rootStatusText.setTextColor(Color.parseColor("#FBBF24"))
            }
        }
    }

    private fun testChikuVoice() {
        val sample = "Namaste Boss! Main Chiku hoon. Ab batao, meri ye nayi awaaz kaisi lag rahi hai?"
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            Toast.makeText(this, "Media volume 0 hai Boss — volume badhao!", Toast.LENGTH_LONG).show()
        }

        val liveService = ChikuOverlayService.instance
        if (liveService != null) {
            liveService.speakTest(sample)
            Toast.makeText(this, "Overlay par Chiku bol rahi hai!", Toast.LENGTH_SHORT).show()
            return
        }

        val prefs = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
        val wantAi = prefs.getBoolean(ChikuBrain.KEY_AI_VOICE_ENABLED, true)
        val hasKey = !prefs.getString(ChikuBrain.KEY_GEMINI_API, "").isNullOrBlank()

        if (wantAi && hasKey) {
            Toast.makeText(this, "Generating realistic AI voice...", Toast.LENGTH_SHORT).show()
            activityScope.launch {
                val wavBytes = ChikuBrain.synthesizeSpeechWav(this@MainActivity, sample)
                if (isDestroyed || isFinishing) return@launch
                if (wavBytes != null && playTestWav(wavBytes)) {
                    return@launch
                }
                playLocalTestTts(sample)
            }
        } else {
            playLocalTestTts(sample)
        }
    }

    private fun playTestWav(wavBytes: ByteArray): Boolean {
        return try {
            releaseTestPlayer()
            val f = File(cacheDir, "chiku_test_${System.currentTimeMillis()}.wav")
            FileOutputStream(f).use { it.write(wavBytes) }
            testWavFile = f
            testMediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(f.absolutePath)
                setOnCompletionListener { releaseTestPlayer() }
                setOnErrorListener { _, _, _ ->
                    releaseTestPlayer()
                    true
                }
                prepare()
                start()
            }
            true
        } catch (_: Exception) {
            releaseTestPlayer()
            false
        }
    }

    private fun releaseTestPlayer() {
        try {
            testMediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            testMediaPlayer?.release()
        } catch (_: Exception) {
        }
        testMediaPlayer = null
        try {
            testWavFile?.delete()
        } catch (_: Exception) {
        }
        testWavFile = null
    }

    private fun playLocalTestTts(sample: String) {
        pendingLocalTestSpeech = sample
        if (testTts == null) {
            initLocalTestTts(preferGoogleEngine = true)
        } else {
            speakLocalTestTts(sample)
        }
    }

    private fun initLocalTestTts(preferGoogleEngine: Boolean) {
        try {
            testTts?.stop()
            testTts?.shutdown()
        } catch (_: Exception) {
        }
        val listener = TextToSpeech.OnInitListener { status ->
            if (isDestroyed || isFinishing) return@OnInitListener
            if (status == TextToSpeech.SUCCESS) {
                val engine = testTts ?: return@OnInitListener
                try {
                    engine.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                } catch (_: Exception) {
                }
                engine.setPitch(0.96f)
                engine.setSpeechRate(0.94f)
                val langPref = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(ChikuBrain.KEY_VOICE_LANG, "en-IN") ?: "en-IN"
                val langCode = if (langPref == "hi-IN") "hi" else "en"
                val bestVoice = try {
                    engine.voices?.filter { it.locale?.language.equals(langCode, true) }
                        ?.maxByOrNull { v ->
                            var s = v.quality * 10
                            if (v.locale?.country.equals("IN", true)) s += 250
                            if (!v.isNetworkConnectionRequired && v.quality >= Voice.QUALITY_HIGH) s += 80
                            s
                        }
                } catch (_: Exception) {
                    null
                }
                if (bestVoice != null) {
                    try {
                        engine.voice = bestVoice
                    } catch (_: Exception) {
                        engine.language = Locale.Builder().setLanguage(langCode).setRegion("IN").build()
                    }
                } else {
                    engine.language = Locale.Builder().setLanguage(langCode).setRegion("IN").build()
                }
                pendingLocalTestSpeech?.let { speakLocalTestTts(it) }
            } else if (!triedDefaultTestTts) {
                triedDefaultTestTts = true
                initLocalTestTts(preferGoogleEngine = false)
            } else {
                Toast.makeText(this, "TTS engine nahi mila — Google TTS install karo!", Toast.LENGTH_LONG).show()
            }
        }
        testTts = try {
            if (preferGoogleEngine) TextToSpeech(this, listener, "com.google.android.tts")
            else TextToSpeech(this, listener)
        } catch (_: Exception) {
            null
        }
    }

    private fun speakLocalTestTts(text: String) {
        pendingLocalTestSpeech = null
        try {
            testTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "chiku_test_${System.currentTimeMillis()}")
            Toast.makeText(this, "Testing HD phone voice...", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "TTS speak failed!", Toast.LENGTH_SHORT).show()
        }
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
            Toast.makeText(this, "Overlay allow karo (ya Root 1-Tap Setup dabao)!", Toast.LENGTH_LONG).show()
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
            Toast.makeText(this, "Chiku AI Live! Roaming + Permanent Mic ON.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Start failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updatePermissionStatuses(refreshRoot = false)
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
        releaseTestPlayer()
        try {
            testTts?.stop()
            testTts?.shutdown()
        } catch (_: Exception) {
        }
        testTts = null
        super.onDestroy()
    }
}
