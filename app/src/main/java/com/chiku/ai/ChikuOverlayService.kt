package com.chiku.ai

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

class ChikuOverlayService : Service(), TextToSpeech.OnInitListener {

    companion object {
        @Volatile
        var instance: ChikuOverlayService? = null
            private set

        private const val GOOGLE_TTS_PKG = "com.google.android.tts"
        private const val LISTENING_WATCHDOG_MS = 18_000L
    }

    private lateinit var windowManager: WindowManager
    private lateinit var rootContainer: LinearLayout
    private lateinit var bubbleView: TextView
    private lateinit var waveContainer: LinearLayout
    private val waveBars = mutableListOf<View>()
    private lateinit var avatarStage: FrameLayout
    private lateinit var auraView: View
    private lateinit var avatarView: ImageView
    private lateinit var micBtn: TextView
    private lateinit var chatRow: LinearLayout
    private lateinit var chatInput: EditText
    private lateinit var params: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val idleAnimators = mutableListOf<ObjectAnimator>()
    private val talkAnimators = mutableListOf<ObjectAnimator>()

    private var idleBitmap: Bitmap? = null
    private var talkBitmap: Bitmap? = null
    private var isMouthOpen = false

    private var speechRecognizer: SpeechRecognizer? = null
    private var continuousMicEnabled = true
    private var isListening = false
    private var isSpeaking = false
    private var isProcessingQuery = false
    private var isChatOpen = false
    private var isServiceDestroyed = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var triedGoogleTts = false
    private var currentTtsLocaleTag = ""
    private var pendingSpeechText: String? = null
    private var lastSpokenReply: String = "Hello Boss! Main Chiku hoon, ab main bol bhi sakti hoon aur lagatar sun bhi rahi hoon!"

    private var lastRmsUpdateMs = 0L
    private var liveMicStartTriggered = false

    // Runnables
    private val restartListeningRunnable = Runnable {
        if (!isServiceDestroyed && continuousMicEnabled && !isSpeaking && !isProcessingQuery && !isChatOpen) {
            startListeningInternal()
        }
    }

    private val listeningWatchdogRunnable = Runnable {
        if (!isServiceDestroyed && continuousMicEnabled && !isSpeaking && !isProcessingQuery && !isChatOpen) {
            stopRecognizerOnly()
            scheduleRestartListening(350L)
        }
    }

    private val speechWatchdogRunnable = Runnable {
        if (!isServiceDestroyed && isSpeaking) {
            finishSpeakingAndResumeMic()
        }
    }

    private val lipSyncRunnable = object : Runnable {
        override fun run() {
            if (isServiceDestroyed || !isSpeaking) return

            // If user added chiku_avatar_talk.png, swap closed/open mouth frames for real lip-sync!
            val openBmp = talkBitmap
            val closedBmp = idleBitmap
            if (openBmp != null && closedBmp != null) {
                isMouthOpen = !isMouthOpen
                avatarView.setImageBitmap(if (isMouthOpen) openBmp else closedBmp)
            }

            // Animate talking equalizer wave bars
            updateWaveBars(speaking = true, rmsNormalized = 0.7f)
            mainHandler.postDelayed(this, Random.nextLong(115L, 175L))
        }
    }

    private val greetingFallbackRunnable = Runnable {
        if (!isServiceDestroyed && !liveMicStartTriggered) {
            liveMicStartTriggered = true
            if (continuousMicEnabled && !isSpeaking && !isProcessingQuery && !isChatOpen) {
                scheduleRestartListening(200L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForegroundNotification()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        loadAvatarBitmaps()
        initTts(useGoogleEngine = false)

        buildOverlayUI()
        attachDragAndTapListener()
        startIdleAnimations()

        // Greet user aloud and then automatically enter Always-On Live Listening mode
        mainHandler.postDelayed({
            val greeting = "Hello Boss! Chiku ready hai, ab main live sun rahi hoon."
            lastSpokenReply = greeting
            showBubble(greeting, Color.parseColor("#38BDF8"))
            speakOut(greeting)
            // Fallback in case device TTS engine is slow/broken so mic still starts automatically
            mainHandler.postDelayed(greetingFallbackRunnable, 3500L)
        }, 400L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    /** Called by MainActivity's "Test Voice" button to check TTS & talking animation live. */
    fun speakTest(message: String) {
        mainHandler.post {
            if (isServiceDestroyed) return@post
            lastSpokenReply = message
            showBubble(message, Color.parseColor("#22D3EE"))
            speakOut(message)
        }
    }

    /** Called when user switches Hindi / Hinglish voice language in MainActivity. */
    fun refreshVoiceLanguage() {
        mainHandler.post {
            if (isServiceDestroyed) return@post
            currentTtsLocaleTag = ""
            if (isListening) {
                stopRecognizerOnly()
                scheduleRestartListening(250L)
            }
        }
    }

    private fun loadAvatarBitmaps() {
        try {
            assets.open("chiku_avatar.png").use { input ->
                idleBitmap = BitmapFactory.decodeStream(input)
            }
        } catch (_: Exception) {
            idleBitmap = null
        }

        // Optional open-mouth sprite for true frame-by-frame anime lip-sync
        try {
            assets.open("chiku_avatar_talk.png").use { input ->
                talkBitmap = BitmapFactory.decodeStream(input)
            }
        } catch (_: Exception) {
            talkBitmap = null
        }
    }

    private fun initTts(useGoogleEngine: Boolean) {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        ttsReady = false
        tts = try {
            if (useGoogleEngine) {
                triedGoogleTts = true
                TextToSpeech(this, this, GOOGLE_TTS_PKG)
            } else {
                TextToSpeech(this, this)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildOverlayUI() {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        // 1. Speech Bubble (Tap bubble to replay Chiku's last spoken reply!)
        bubbleView = TextView(this).apply {
            text = "Chiku AI Live!"
            setTextColor(Color.parseColor("#F0F9FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            maxWidth = dp(245)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = createBubbleBackground(Color.parseColor("#38BDF8"))
            elevation = dp(6).toFloat()
            setOnClickListener {
                if (lastSpokenReply.isNotBlank() && !isSpeaking) {
                    showBubble(lastSpokenReply, Color.parseColor("#22D3EE"))
                    speakOut(lastSpokenReply)
                }
            }
        }
        rootContainer.addView(
            bubbleView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        )

        // 2. Live Voice Equalizer Wave Bar (Pink when listening, Cyan when speaking)
        waveContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#AA0B1528"))
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
            visibility = View.INVISIBLE
        }
        repeat(5) {
            val bar = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(4).toFloat()
                    setColor(Color.parseColor("#22D3EE"))
                }
            }
            waveBars.add(bar)
            waveContainer.addView(
                bar,
                LinearLayout.LayoutParams(dp(4), dp(5)).apply {
                    leftMargin = dp(2)
                    rightMargin = dp(2)
                }
            )
        }
        rootContainer.addView(
            waveContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(22)
            ).apply { bottomMargin = dp(2) }
        )

        // 3. Avatar Stage (Aura glow + Animated Peacock Avatar)
        avatarStage = FrameLayout(this)

        auraView = View(this).apply {
            background = createRadialAura("#5538BDF8")
            alpha = 0.25f
        }
        avatarStage.addView(
            auraView,
            FrameLayout.LayoutParams(dp(146), dp(146), Gravity.CENTER)
        )

        avatarView = ImageView(this).apply {
            val bmp = idleBitmap
            if (bmp != null) {
                setImageBitmap(bmp)
            } else {
                setImageResource(android.R.drawable.sym_def_app_icon)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Chiku AI Avatar"
        }
        avatarStage.addView(
            avatarView,
            FrameLayout.LayoutParams(dp(138), dp(175), Gravity.CENTER)
        )
        avatarView.post {
            avatarView.pivotX = avatarView.width * 0.5f
            avatarView.pivotY = avatarView.height * 0.90f
        }

        rootContainer.addView(avatarStage, LinearLayout.LayoutParams(dp(150), dp(178)))

        // 4. Floating Control Pill (LIVE Mic toggle, Chat, Close)
        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#DD0F172A"))
                setStroke(dp(1), Color.parseColor("#8838BDF8"))
            }
        }

        micBtn = TextView(this).apply {
            text = "🎤 LIVE"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = createMicPillBackground("#16A34A")
            setOnClickListener { toggleContinuousMic() }
        }

        val chatBtn = createRoundIconButton("💬", "#334155") {
            if (isChatOpen) closeChatInput() else openChatInput()
        }

        val closeBtn = createRoundIconButton("✕", "#7F1D1D") {
            stopSelf()
        }

        controlBar.addView(
            micBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(30)
            ).apply { rightMargin = dp(6) }
        )
        controlBar.addView(
            chatBtn,
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(6) }
        )
        controlBar.addView(
            closeBtn,
            LinearLayout.LayoutParams(dp(30), dp(30))
        )

        rootContainer.addView(
            controlBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        )

        // 5. Collapsible Overlay Text Input Row
        chatRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#EE0B1528"))
                setStroke(dp(1), Color.parseColor("#AA38BDF8"))
            }
        }

        chatInput = EditText(this).apply {
            hint = "Chiku se likh kar poocho..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = null
            maxLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitTypedMessage()
                    true
                } else {
                    false
                }
            }
        }

        val sendBtn = TextView(this).apply {
            text = "➤"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#0284C7"))
            }
            setOnClickListener { submitTypedMessage() }
        }

        chatRow.addView(chatInput, LinearLayout.LayoutParams(dp(170), LinearLayout.LayoutParams.WRAP_CONTENT))
        chatRow.addView(
            sendBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(4) }
        )
        rootContainer.addView(
            chatRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (resources.displayMetrics.widthPixels * 0.42f).toInt()
            y = (resources.displayMetrics.heightPixels * 0.28f).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        try {
            windowManager.addView(rootContainer, params)
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun createBubbleBackground(strokeColor: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(16).toFloat()
        setColor(Color.parseColor("#E60B1528"))
        setStroke(dp(1), strokeColor)
    }

    private fun createMicPillBackground(bgHex: String) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(16).toFloat()
        setColor(Color.parseColor(bgHex))
    }

    private fun createRoundIconButton(label: String, bgHex: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(bgHex))
        }
        setOnClickListener { onClick() }
    }

    private fun createRadialAura(centerHex: String) = GradientDrawable().apply {
        gradientType = GradientDrawable.RADIAL_GRADIENT
        gradientRadius = dp(76).toFloat()
        colors = intArrayOf(Color.parseColor(centerHex), Color.TRANSPARENT)
    }

    private fun attachDragAndTapListener() {
        avatarStage.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f
            private var isDragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        isDragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - initialTouchX
                        val dy = event.rawY - initialTouchY
                        if (abs(dx) > dp(8) || abs(dy) > dp(8)) {
                            isDragging = true
                        }
                        if (isDragging) {
                            val maxX = (resources.displayMetrics.widthPixels - dp(125)).coerceAtLeast(0)
                            val maxY = (resources.displayMetrics.heightPixels - dp(160)).coerceAtLeast(0)
                            params.x = (initialX + dx.toInt()).coerceIn(0, maxX)
                            params.y = (initialY + dy.toInt()).coerceIn(0, maxY)
                            safeUpdateLayout()
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!isDragging) {
                            v.performClick()
                            // Quick tap = interrupt speaking & immediately start listening live
                            if (isSpeaking) {
                                stopSpeakingOnly()
                            }
                            continuousMicEnabled = true
                            updateMicVisual()
                            if (!isListening && !isProcessingQuery) {
                                scheduleRestartListening(120L)
                            }
                        }
                        return true
                    }
                }
                return false
            }
        })
    }

    /** Idle animation runs on avatarStage so talking bounce on avatarView never conflicts. */
    private fun startIdleAnimations() {
        val floatAnim = ObjectAnimator.ofFloat(avatarStage, "translationY", 0f, -dp(8).toFloat()).apply {
            duration = 2400L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val swayAnim = ObjectAnimator.ofFloat(avatarStage, "rotation", -1.8f, 1.8f).apply {
            duration = 3400L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        idleAnimators.addAll(listOf(floatAnim, swayAnim))
    }

    private fun startTalkingAnimation() {
        stopTalkingAnimation()
        auraView.background = createRadialAura("#AA22D3EE")
        waveContainer.visibility = View.VISIBLE

        val auraPulse = ObjectAnimator.ofFloat(auraView, "alpha", 0.35f, 0.95f).apply {
            duration = 280L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
        val bounceY = ObjectAnimator.ofFloat(avatarView, "translationY", 0f, -dp(7).toFloat()).apply {
            duration = 190L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val talkScaleY = ObjectAnimator.ofFloat(avatarView, "scaleY", 0.985f, 1.055f).apply {
            duration = 190L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
        val talkScaleX = ObjectAnimator.ofFloat(avatarView, "scaleX", 1.015f, 0.985f).apply {
            duration = 190L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }

        talkAnimators.addAll(listOf(auraPulse, bounceY, talkScaleY, talkScaleX))
        mainHandler.removeCallbacks(lipSyncRunnable)
        mainHandler.post(lipSyncRunnable)
    }

    private fun stopTalkingAnimation() {
        mainHandler.removeCallbacks(lipSyncRunnable)
        talkAnimators.forEach { it.cancel() }
        talkAnimators.clear()

        avatarView.translationY = 0f
        avatarView.scaleX = 1f
        avatarView.scaleY = 1f
        auraView.alpha = if (isListening) 0.55f else 0.22f
        if (!isListening) {
            waveContainer.visibility = View.INVISIBLE
        }
        idleBitmap?.let {
            isMouthOpen = false
            avatarView.setImageBitmap(it)
        }
    }

    private fun updateWaveBars(speaking: Boolean, rmsNormalized: Float) {
        val barColor = Color.parseColor(if (speaking) "#22D3EE" else "#F472B6")
        val maxHeight = dp(16)
        val minHeight = dp(4)
        for (bar in waveBars) {
            val weight = Random.nextFloat() * 0.65f + 0.35f
            val h = (minHeight + (maxHeight - minHeight) * rmsNormalized.coerceIn(0.15f, 1f) * weight).toInt()
            val lp = bar.layoutParams
            lp.height = h.coerceIn(minHeight, maxHeight)
            bar.layoutParams = lp
            bar.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(4).toFloat()
                setColor(barColor)
            }
        }
    }

    private fun openChatInput() {
        isChatOpen = true
        mainHandler.removeCallbacks(restartListeningRunnable)
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        stopRecognizerOnly()

        chatRow.visibility = View.VISIBLE
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        safeUpdateLayout()

        mainHandler.postDelayed({
            chatInput.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(chatInput, InputMethodManager.SHOW_IMPLICIT)
        }, 120L)
    }

    private fun closeChatInput() {
        isChatOpen = false
        chatInput.windowToken?.let { token ->
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(token, 0)
        }
        chatRow.visibility = View.GONE
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        safeUpdateLayout()

        if (continuousMicEnabled && !isSpeaking && !isProcessingQuery) {
            scheduleRestartListening(450L)
        }
    }

    private fun submitTypedMessage() {
        val text = chatInput.text.toString().trim()
        chatInput.setText("")
        closeChatInput()
        if (text.isNotEmpty()) {
            handleUserPrompt(text)
        }
    }

    // ---------- ALWAYS-ON CONTINUOUS MIC ENGINE ----------

    private fun toggleContinuousMic() {
        if (continuousMicEnabled) {
            continuousMicEnabled = false
            mainHandler.removeCallbacks(restartListeningRunnable)
            mainHandler.removeCallbacks(listeningWatchdogRunnable)
            stopRecognizerOnly()
            updateMicVisual()
            showBubble("Mic paused! Sunne ke liye '🎤 OFF' dabao.", Color.parseColor("#64748B"))
        } else {
            continuousMicEnabled = true
            if (isSpeaking) stopSpeakingOnly()
            updateMicVisual()
            scheduleRestartListening(150L)
        }
    }

    private fun scheduleRestartListening(delayMs: Long) {
        if (isServiceDestroyed || !continuousMicEnabled || isSpeaking || isProcessingQuery || isChatOpen) return
        mainHandler.removeCallbacks(restartListeningRunnable)
        mainHandler.postDelayed(restartListeningRunnable, delayMs)
    }

    private fun startListeningInternal() {
        if (isServiceDestroyed || !continuousMicEnabled || isSpeaking || isProcessingQuery || isChatOpen) return

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            continuousMicEnabled = false
            updateMicVisual()
            showBubble("Mic permission allow karo Boss (ya Root Auto-Setup dabao)!", Color.parseColor("#FB7185"))
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            continuousMicEnabled = false
            updateMicVisual()
            showBubble("Voice engine nahi mila — 💬 se type karo!", Color.parseColor("#FBBF24"))
            return
        }

        liveMicStartTriggered = true
        stopRecognizerOnly()

        mainHandler.post {
            try {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            isListening = true
                            updateMicVisual()
                            auraView.background = createRadialAura("#77F472B6")
                            auraView.alpha = 0.55f
                            waveContainer.visibility = View.VISIBLE
                            updateWaveBars(speaking = false, rmsNormalized = 0.25f)
                            resetListeningWatchdog()
                        }

                        override fun onBeginningOfSpeech() {
                            resetListeningWatchdog()
                        }

                        override fun onRmsChanged(rmsdB: Float) {
                            val now = System.currentTimeMillis()
                            if (now - lastRmsUpdateMs > 90L && isListening && !isSpeaking) {
                                lastRmsUpdateMs = now
                                val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.18f, 1f)
                                updateWaveBars(speaking = false, rmsNormalized = normalized)
                            }
                        }

                        override fun onBufferReceived(buffer: ByteArray?) {}

                        override fun onEndOfSpeech() {
                            // Do NOT restart here — wait for onResults or onError to deliver text cleanly
                            resetListeningWatchdog()
                        }

                        override fun onError(error: Int) {
                            isListening = false
                            mainHandler.removeCallbacks(listeningWatchdogRunnable)
                            updateMicVisual()

                            if (!continuousMicEnabled || isSpeaking || isProcessingQuery || isChatOpen || isServiceDestroyed) {
                                return
                            }

                            val retryDelay = when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH,
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 250L
                                SpeechRecognizer.ERROR_CLIENT -> 600L
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 950L
                                SpeechRecognizer.ERROR_AUDIO -> 1400L
                                SpeechRecognizer.ERROR_SERVER -> 1500L
                                SpeechRecognizer.ERROR_NETWORK,
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                                    showBubble("Voice net slow hai — retry kar rahi hoon...", Color.parseColor("#FBBF24"))
                                    1800L
                                }
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                    continuousMicEnabled = false
                                    updateMicVisual()
                                    showBubble("Mic permission allow karo Boss!", Color.parseColor("#FB7185"))
                                    return
                                }
                                else -> 1100L
                            }
                            scheduleRestartListening(retryDelay)
                        }

                        override fun onResults(results: Bundle?) {
                            isListening = false
                            mainHandler.removeCallbacks(listeningWatchdogRunnable)
                            updateMicVisual()

                            val spoken = results
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                                ?.trim()

                            if (!spoken.isNullOrEmpty()) {
                                handleUserPrompt(spoken)
                            } else if (continuousMicEnabled) {
                                scheduleRestartListening(280L)
                            }
                        }

                        override fun onPartialResults(partialResults: Bundle?) {
                            val partial = partialResults
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                            if (!partial.isNullOrBlank()) {
                                resetListeningWatchdog()
                                showBubble("\"$partial...\"", Color.parseColor("#F472B6"))
                            }
                        }

                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }

                val voiceLang = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(ChikuBrain.KEY_VOICE_LANG, "en-IN") ?: "en-IN"

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceLang)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, voiceLang)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MS, 1800L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MS, 1400L)
                }

                speechRecognizer?.startListening(intent)
                resetListeningWatchdog()
            } catch (_: Exception) {
                isListening = false
                updateMicVisual()
                scheduleRestartListening(1200L)
            }
        }
    }

    private fun resetListeningWatchdog() {
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        mainHandler.postDelayed(listeningWatchdogRunnable, LISTENING_WATCHDOG_MS)
    }

    private fun stopRecognizerOnly() {
        isListening = false
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        if (!isSpeaking) {
            waveContainer.visibility = View.INVISIBLE
            auraView.alpha = 0.22f
        }
        updateMicVisual()
    }

    private fun updateMicVisual() {
        mainHandler.post {
            when {
                !continuousMicEnabled -> {
                    micBtn.text = "🎤 OFF"
                    micBtn.background = createMicPillBackground("#475569")
                }
                isListening -> {
                    micBtn.text = "● LIVE"
                    micBtn.background = createMicPillBackground("#EC4899")
                }
                isSpeaking -> {
                    micBtn.text = "🔊 TALK"
                    micBtn.background = createMicPillBackground("#0284C7")
                }
                else -> {
                    micBtn.text = "🎤 LIVE"
                    micBtn.background = createMicPillBackground("#16A34A")
                }
            }
        }
    }

    // ---------- QUERY & SPEECH (TTS) ENGINE ----------

    private fun handleUserPrompt(prompt: String) {
        isProcessingQuery = true
        mainHandler.removeCallbacks(restartListeningRunnable)
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        stopRecognizerOnly()

        showBubble("Soch rahi hoon... ✨", Color.parseColor("#A78BFA"))

        serviceScope.launch {
            val reply = try {
                ChikuBrain.processQuery(this@ChikuOverlayService, prompt)
            } catch (_: Exception) {
                "Oops Boss, kuch error aaya—phir se bolo!"
            } finally {
                isProcessingQuery = false
            }

            if (isServiceDestroyed) return@launch
            lastSpokenReply = reply
            showBubble(reply, Color.parseColor("#38BDF8"))
            speakOut(reply)
        }
    }

    private fun showBubble(text: String, borderColor: Int = Color.parseColor("#38BDF8")) {
        mainHandler.post {
            bubbleView.text = text
            bubbleView.background = createBubbleBackground(borderColor)
        }
    }

    override fun onInit(status: Int) {
        if (isServiceDestroyed) return
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            try {
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
            } catch (_: Exception) {
            }
            engine.setPitch(1.10f)
            engine.setSpeechRate(1.0f)
            applyPreferredTtsLanguage(engine, forceHindi = false)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        if (!isServiceDestroyed) {
                            isSpeaking = true
                            updateMicVisual()
                            bubbleView.background = createBubbleBackground(Color.parseColor("#22D3EE"))
                            startTalkingAnimation()
                        }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post { finishSpeakingAndResumeMic() }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post { finishSpeakingAndResumeMic() }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    mainHandler.post { finishSpeakingAndResumeMic() }
                }
            })
            ttsReady = true

            val queued = pendingSpeechText
            pendingSpeechText = null
            if (!queued.isNullOrBlank()) {
                speakOut(queued)
            }
        } else if (!triedGoogleTts) {
            // Fallback to Google Text-to-Speech engine on custom/debloated ROMs
            initTts(useGoogleEngine = true)
        } else {
            ttsReady = false
            showBubble("TTS voice engine nahi mila — Google TTS install karo Boss!", Color.parseColor("#FBBF24"))
            scheduleRestartListening(500L)
        }
    }

    private fun applyPreferredTtsLanguage(engine: TextToSpeech, forceHindi: Boolean) {
        val savedPref = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(ChikuBrain.KEY_VOICE_LANG, "en-IN") ?: "en-IN"
        val wantHindi = forceHindi || savedPref == "hi-IN"
        val targetTag = if (wantHindi) "hi-IN" else "en-IN"
        if (currentTtsLocaleTag == targetTag) return

        val preferred = if (wantHindi) Locale("hi", "IN") else Locale("en", "IN")
        val res = engine.setLanguage(preferred)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            val fallbackRes = engine.setLanguage(Locale("en", "US"))
            if (fallbackRes == TextToSpeech.LANG_MISSING_DATA || fallbackRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.language = Locale.getDefault()
            }
        }
        currentTtsLocaleTag = targetTag
    }

    private fun speakOut(rawText: String) {
        val speechText = rawText
            .replace(Regex("[^\\p{L}\\p{N}\\p{M}\\s.,!?':;/%-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (speechText.isEmpty()) {
            finishSpeakingAndResumeMic()
            return
        }

        // Pause Continuous Mic while Chiku speaks so she doesn't hear herself
        mainHandler.removeCallbacks(restartListeningRunnable)
        stopRecognizerOnly()

        if (!ttsReady || tts == null) {
            pendingSpeechText = speechText
            // Still animate talking briefly & resume mic after safety window if TTS stays unavailable
            isSpeaking = true
            updateMicVisual()
            startTalkingAnimation()
            mainHandler.removeCallbacks(speechWatchdogRunnable)
            mainHandler.postDelayed(speechWatchdogRunnable, 2800L)
            return
        }

        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            showBubble("$rawText\n(Media volume 0 hai Boss!)", Color.parseColor("#FBBF24"))
        }

        val engine = tts ?: return
        val hasDevanagari = speechText.any { it in '\u0900'..'\u097F' }
        applyPreferredTtsLanguage(engine, forceHindi = hasDevanagari)

        isSpeaking = true
        updateMicVisual()
        startTalkingAnimation()

        val watchdogMs = (speechText.length * 90L).coerceIn(2600L, 16_000L)
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        mainHandler.postDelayed(speechWatchdogRunnable, watchdogMs)

        try {
            val uid = "chiku_reply_${System.currentTimeMillis()}"
            val result = engine.speak(speechText, TextToSpeech.QUEUE_FLUSH, null, uid)
            if (result == TextToSpeech.ERROR) {
                finishSpeakingAndResumeMic()
            }
        } catch (_: Exception) {
            finishSpeakingAndResumeMic()
        }
    }

    private fun stopSpeakingOnly() {
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        isSpeaking = false
        stopTalkingAnimation()
        updateMicVisual()
    }

    private fun finishSpeakingAndResumeMic() {
        if (isServiceDestroyed) return
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        isSpeaking = false
        stopTalkingAnimation()
        bubbleView.background = createBubbleBackground(Color.parseColor("#38BDF8"))
        updateMicVisual()

        if (continuousMicEnabled && !isProcessingQuery && !isChatOpen) {
            scheduleRestartListening(380L)
        }
    }

    private fun safeUpdateLayout() {
        try {
            windowManager.updateViewLayout(rootContainer, params)
        } catch (_: Exception) {
        }
    }

    private fun startForegroundNotification() {
        val channelId = "chiku_ai_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Chiku AI Live",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Chiku AI • Live")
            .setContentText("Always-on voice & Hybrid phone control active!")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMic) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(1, notification)
            }
        } catch (_: Exception) {
            startForeground(1, notification)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        instance = null
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        idleAnimators.forEach { it.cancel() }
        idleAnimators.clear()
        talkAnimators.forEach { it.cancel() }
        talkAnimators.clear()

        stopRecognizerOnly()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null

        if (::rootContainer.isInitialized) {
            try {
                windowManager.removeView(rootContainer)
            } catch (_: Exception) {
            }
        }
        if (::avatarView.isInitialized) {
            avatarView.setImageDrawable(null)
        }
        idleBitmap = null
        talkBitmap = null

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
