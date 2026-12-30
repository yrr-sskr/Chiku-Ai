package com.chiku.ai

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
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
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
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
import android.speech.tts.Voice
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.random.Random

class ChikuOverlayService : Service(), TextToSpeech.OnInitListener {

    companion object {
        @Volatile
        var instance: ChikuOverlayService? = null
            private set

        private const val GOOGLE_TTS_PKG = "com.google.android.tts"
        private const val LISTENING_WATCHDOG_MS = 18_000L

        // Permanent AudioRecord Mic (16 kHz mono 16-bit PCM = 40ms frames)
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_SAMPLES = 640 // 40ms
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val PRE_ROLL_FRAMES = 10 // 400ms before speech starts
        private const val START_TRIGGER_FRAMES = 2 // 80ms debounce
        private const val END_SILENCE_FRAMES = 22 // ~880ms trailing silence
        private const val MIN_VOICED_FRAMES = 6 // >= 240ms real voice
        private const val MAX_UTTERANCE_FRAMES = 250 // 10s max clip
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
    private lateinit var roamBtn: TextView
    private lateinit var chatRow: LinearLayout
    private lateinit var chatInput: EditText
    private lateinit var params: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val idleAnimators = mutableListOf<ObjectAnimator>()
    private val talkAnimators = mutableListOf<ObjectAnimator>()
    private var roamAnimator: ValueAnimator? = null

    private var idleBitmap: Bitmap? = null
    private var talkBitmap: Bitmap? = null
    private var isMouthOpen = false

    // Shared volatile state flags
    @Volatile private var continuousMicEnabled = true
    @Volatile private var roamingEnabled = true
    @Volatile private var isDragging = false
    @Volatile private var isListening = false
    @Volatile private var isUserSpeakingVad = false
    @Volatile private var isSpeaking = false
    @Volatile private var isProcessingQuery = false
    @Volatile private var isChatOpen = false
    @Volatile private var isServiceDestroyed = false
    @Volatile private var postSpeechCooldownUntilMs = 0L

    // Permanent AudioRecord Mic state (ZERO beep, ZERO chalu-band!)
    private val permanentMicRunning = AtomicBoolean(false)
    private var permanentMicThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    // Fallback SpeechRecognizer (used only when no Gemini API key is saved)
    private var speechRecognizer: SpeechRecognizer? = null

    // Voice output (Gemini 3.8 HD AI Voice via MediaPlayer + Upgraded Natural Google TTS fallback)
    private val speechGeneration = AtomicInteger(0)
    private var mediaPlayer: MediaPlayer? = null
    private var activeTempAudioFile: File? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var triedDefaultTts = false
    private var currentTtsLocaleTag = ""
    private var pendingLocalSpeechText: String? = null
    private var lastSpokenReply: String =
        "Hello Boss! Main Chiku hoon, ab main screen par ghoom bhi rahi hoon aur real voice mein bol bhi sakti hoon!"

    private var lastRmsUpdateMs = 0L
    private var facingLeft = false

    // Runnables
    private val nextRoamRunnable = Runnable {
        if (!isServiceDestroyed && roamingEnabled && !isDragging && !isChatOpen && !isSpeaking) {
            performNextRoamStep()
        }
    }

    private val restartFallbackRecognizerRunnable = Runnable {
        if (!isServiceDestroyed && continuousMicEnabled && !hasGeminiKey() &&
            !isSpeaking && !isProcessingQuery && !isChatOpen
        ) {
            startFallbackSpeechRecognizer()
        }
    }

    private val listeningWatchdogRunnable = Runnable {
        if (!isServiceDestroyed && continuousMicEnabled && !hasGeminiKey() &&
            !isSpeaking && !isProcessingQuery && !isChatOpen
        ) {
            stopFallbackRecognizerOnly()
            scheduleFallbackRecognizer(450L)
        }
    }

    private val speechWatchdogRunnable = Runnable {
        if (!isServiceDestroyed && isSpeaking) {
            finishSpeakingAndResume()
        }
    }

    private val lipSyncRunnable = object : Runnable {
        override fun run() {
            if (isServiceDestroyed || !isSpeaking) return

            val openBmp = talkBitmap
            val closedBmp = idleBitmap
            if (openBmp != null && closedBmp != null) {
                isMouthOpen = !isMouthOpen
                avatarView.setImageBitmap(if (isMouthOpen) openBmp else closedBmp)
            }

            updateWaveBars(speaking = true, rmsNormalized = 0.72f)
            mainHandler.postDelayed(this, Random.nextLong(115L, 175L))
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForegroundNotification()

        val prefs = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
        roamingEnabled = prefs.getBoolean(ChikuBrain.KEY_ROAMING_ENABLED, true)

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        loadAvatarBitmaps()

        buildOverlayUI()
        attachDragAndTapListener()
        startIdleAnimations()
        initLocalTts(preferGoogleEngine = true)

        mainHandler.postDelayed({
            val greeting = "Hello Boss! Chiku live hai, ab main apni marzi se ghoomungi aur permanent sun rahi hoon."
            lastSpokenReply = greeting
            showBubble(greeting, Color.parseColor("#38BDF8"))
            speakOut(greeting)
            // Start permanent mic immediately (echo protection keeps Chiku from hearing herself!)
            startListeningEngine()
            // Start autonomous free roaming smoothly
            if (roamingEnabled) {
                scheduleNextRoam(2800L)
            }
        }, 350L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    private fun hasGeminiKey(): Boolean {
        return getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(ChikuBrain.KEY_GEMINI_API, "")
            ?.trim()
            .orEmpty()
            .isNotEmpty()
    }

    fun speakTest(message: String) {
        mainHandler.post {
            if (isServiceDestroyed) return@post
            lastSpokenReply = message
            showBubble(message, Color.parseColor("#22D3EE"))
            speakOut(message)
        }
    }

    fun refreshVoiceSettings() {
        mainHandler.post {
            if (isServiceDestroyed) return@post
            currentTtsLocaleTag = ""
            if (continuousMicEnabled) {
                // Switch seamlessly between permanent AudioRecord (key) and fallback SpeechRecognizer (no key)
                if (hasGeminiKey() && !permanentMicRunning.get()) {
                    stopFallbackRecognizerOnly()
                    startPermanentAudioRecordMic()
                } else if (!hasGeminiKey() && permanentMicRunning.get()) {
                    stopPermanentMic()
                    scheduleFallbackRecognizer(350L)
                }
            }
            updateMicVisual()
        }
    }

    fun refreshRoamingSetting() {
        mainHandler.post {
            if (isServiceDestroyed) return@post
            val prefs = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
            roamingEnabled = prefs.getBoolean(ChikuBrain.KEY_ROAMING_ENABLED, true)
            updateRoamVisual()
            if (roamingEnabled && !isDragging && !isChatOpen && !isSpeaking) {
                scheduleNextRoam(600L)
            } else {
                pauseRoaming()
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

        try {
            assets.open("chiku_avatar_talk.png").use { input ->
                talkBitmap = BitmapFactory.decodeStream(input)
            }
        } catch (_: Exception) {
            talkBitmap = null
        }
    }

    private fun initLocalTts(preferGoogleEngine: Boolean) {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        ttsReady = false
        tts = try {
            if (preferGoogleEngine) {
                TextToSpeech(this, this, GOOGLE_TTS_PKG)
            } else {
                triedDefaultTts = true
                TextToSpeech(this, this)
            }
        } catch (_: Exception) {
            if (preferGoogleEngine) {
                triedDefaultTts = true
                try {
                    TextToSpeech(this, this)
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
        }
    }

    private fun buildOverlayUI() {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        // 1. Speech Bubble (Tap to replay last spoken line)
        bubbleView = TextView(this).apply {
            text = "Chiku AI Live!"
            setTextColor(Color.parseColor("#F0F9FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            maxWidth = dp(220)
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

        // 2. Live Equalizer Wave Bar (Pink = hearing you, Cyan = speaking)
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

        // 3. Avatar Stage (Aura Glow + Animated Turning Girl Avatar)
        avatarStage = FrameLayout(this)

        auraView = View(this).apply {
            background = createRadialAura("#5538BDF8")
            alpha = 0.25f
        }
        avatarStage.addView(
            auraView,
            FrameLayout.LayoutParams(dp(140), dp(140), Gravity.CENTER)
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
            cameraDistance = 8000f * resources.displayMetrics.density
        }
        avatarStage.addView(
            avatarView,
            FrameLayout.LayoutParams(dp(130), dp(166), Gravity.CENTER)
        )
        avatarView.post {
            avatarView.pivotX = avatarView.width * 0.5f
            avatarView.pivotY = avatarView.height * 0.90f
        }

        rootContainer.addView(avatarStage, LinearLayout.LayoutParams(dp(144), dp(170)))

        // 4. Compact Floating Control Pill (Permanent LIVE Mic, Roam Toggle, Chat, Close)
        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(4), dp(7), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#DD0F172A"))
                setStroke(dp(1), Color.parseColor("#8838BDF8"))
            }
        }

        micBtn = TextView(this).apply {
            text = "● LIVE"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = createMicPillBackground("#16A34A")
            setOnClickListener { toggleContinuousMic() }
        }

        roamBtn = createRoundIconButton("🚶", if (roamingEnabled) "#0D9488" else "#475569") {
            toggleRoaming()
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
                dp(29)
            ).apply { rightMargin = dp(5) }
        )
        controlBar.addView(roamBtn, LinearLayout.LayoutParams(dp(29), dp(29)).apply { rightMargin = dp(5) })
        controlBar.addView(chatBtn, LinearLayout.LayoutParams(dp(29), dp(29)).apply { rightMargin = dp(5) })
        controlBar.addView(closeBtn, LinearLayout.LayoutParams(dp(29), dp(29)))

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

        chatRow.addView(chatInput, LinearLayout.LayoutParams(dp(165), LinearLayout.LayoutParams.WRAP_CONTENT))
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
            x = (resources.displayMetrics.widthPixels * 0.36f).toInt()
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
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(bgHex))
        }
        setOnClickListener { onClick() }
    }

    private fun createRadialAura(centerHex: String) = GradientDrawable().apply {
        gradientType = GradientDrawable.RADIAL_GRADIENT
        gradientRadius = dp(72).toFloat()
        colors = intArrayOf(Color.parseColor(centerHex), Color.TRANSPARENT)
    }

    // ---------- AUTONOMOUS FREE ROAMING AROUND THE SCREEN ----------

    private fun toggleRoaming() {
        roamingEnabled = !roamingEnabled
        getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ChikuBrain.KEY_ROAMING_ENABLED, roamingEnabled)
            .apply()
        updateRoamVisual()

        if (roamingEnabled) {
            showBubble("Free roaming ON! Ab main poori screen ghoomungi!", Color.parseColor("#2DD4BF"))
            scheduleNextRoam(400L)
        } else {
            pauseRoaming()
            showBubble("Main yahin ruk gayi Boss!", Color.parseColor("#64748B"))
        }
    }

    private fun updateRoamVisual() {
        mainHandler.post {
            if (!::roamBtn.isInitialized) return@post
            roamBtn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(if (roamingEnabled) "#0D9488" else "#475569"))
            }
        }
    }

    private fun scheduleNextRoam(delayMs: Long) {
        mainHandler.removeCallbacks(nextRoamRunnable)
        if (!isServiceDestroyed && roamingEnabled && !isDragging && !isChatOpen && !isSpeaking) {
            mainHandler.postDelayed(nextRoamRunnable, delayMs)
        }
    }

    private fun pauseRoaming() {
        mainHandler.removeCallbacks(nextRoamRunnable)
        roamAnimator?.cancel()
        roamAnimator = null
    }

    private fun performNextRoamStep() {
        if (isServiceDestroyed || !roamingEnabled || isDragging || isChatOpen || isSpeaking) return
        if (!::rootContainer.isInitialized) return

        val metrics = resources.displayMetrics
        val overlayW = rootContainer.width.takeIf { it > 0 } ?: dp(200)
        val overlayH = rootContainer.height.takeIf { it > 0 } ?: dp(245)

        val minX = 0
        val maxX = (metrics.widthPixels - overlayW).coerceAtLeast(minX)
        val minY = dp(32)
        val maxY = (metrics.heightPixels - overlayH - dp(48)).coerceAtLeast(minY)

        if (maxX == minX && maxY == minY) return

        val startX = params.x.coerceIn(minX, maxX)
        val startY = params.y.coerceIn(minY, maxY)

        var targetX = startX
        var targetY = startY
        val minTravel = dp(80).toFloat()

        for (attempt in 0 until 8) {
            val candX = if (maxX > minX) Random.nextInt(minX, maxX + 1) else minX
            val candY = if (maxY > minY) Random.nextInt(minY, maxY + 1) else minY
            if (hypot((candX - startX).toFloat(), (candY - startY).toFloat()) >= minTravel || attempt == 7) {
                targetX = candX
                targetY = candY
                break
            }
        }

        val dx = targetX - startX
        if (abs(dx) > dp(24)) {
            val shouldFaceLeft = dx < 0
            if (shouldFaceLeft != facingLeft) {
                facingLeft = shouldFaceLeft
                avatarView.animate()
                    .rotationY(if (facingLeft) 180f else 0f)
                    .setDuration(260L)
                    .start()
            }
        }

        val dist = hypot(dx.toFloat(), (targetY - startY).toFloat())
        val speedPxPerSec = dp(95).toFloat().coerceAtLeast(180f)
        val durationMs = ((dist / speedPxPerSec) * 1000f).toLong().coerceIn(1500L, 3800L)

        roamAnimator?.cancel()
        roamAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                if (isServiceDestroyed || !roamingEnabled || isDragging || isChatOpen || isSpeaking) {
                    anim.cancel()
                    return@addUpdateListener
                }
                val f = anim.animatedValue as Float
                params.x = (startX + (targetX - startX) * f).toInt()
                params.y = (startY + (targetY - startY) * f).toInt()
                safeUpdateLayout()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled && !isServiceDestroyed && roamingEnabled &&
                        !isDragging && !isChatOpen && !isSpeaking
                    ) {
                        scheduleNextRoam(Random.nextLong(1900L, 4600L))
                    }
                }
            })
            start()
        }
    }

    private fun attachDragAndTapListener() {
        avatarStage.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        pauseRoaming()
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
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val wasDrag = isDragging
                        isDragging = false
                        if (!wasDrag && event.action == MotionEvent.ACTION_UP) {
                            v.performClick()
                            if (isSpeaking) {
                                stopSpeakingOnly()
                                postSpeechCooldownUntilMs = System.currentTimeMillis() + 200L
                            }
                            if (!continuousMicEnabled) {
                                continuousMicEnabled = true
                                startListeningEngine()
                            }
                            updateMicVisual()
                        }
                        if (roamingEnabled && !isChatOpen && !isSpeaking) {
                            scheduleNextRoam(if (wasDrag) 3200L else 1800L)
                        }
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun startIdleAnimations() {
        val floatAnim = ObjectAnimator.ofFloat(avatarStage, "translationY", 0f, -dp(7).toFloat()).apply {
            duration = 2300L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val swayAnim = ObjectAnimator.ofFloat(avatarStage, "rotation", -1.6f, 1.6f).apply {
            duration = 3200L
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
        val bounceY = ObjectAnimator.ofFloat(avatarView, "translationY", 0f, -dp(6).toFloat()).apply {
            duration = 210L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val talkScaleY = ObjectAnimator.ofFloat(avatarView, "scaleY", 0.985f, 1.045f).apply {
            duration = 210L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
        val talkScaleX = ObjectAnimator.ofFloat(avatarView, "scaleX", 1.01f, 0.99f).apply {
            duration = 210L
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
        auraView.alpha = if (isUserSpeakingVad || isListening) 0.55f else 0.22f
        if (!isUserSpeakingVad && !isListening) {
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
            (bar.background as? GradientDrawable)?.setColor(barColor)
        }
    }

    private fun openChatInput() {
        isChatOpen = true
        pauseRoaming()
        mainHandler.removeCallbacks(restartFallbackRecognizerRunnable)
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        stopFallbackRecognizerOnly()

        chatRow.visibility = View.VISIBLE
        val maxLeftX = (resources.displayMetrics.widthPixels - dp(235)).coerceAtLeast(0)
        if (params.x > maxLeftX) params.x = maxLeftX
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

        if (continuousMicEnabled && !hasGeminiKey() && !isSpeaking && !isProcessingQuery) {
            scheduleFallbackRecognizer(450L)
        }
        if (roamingEnabled && !isSpeaking) {
            scheduleNextRoam(2000L)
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

    // ---------- PERMANENT ALWAYS-ON MIC (ZERO BEEP, ZERO CHALU-BAND!) ----------

    private fun toggleContinuousMic() {
        if (continuousMicEnabled) {
            continuousMicEnabled = false
            stopPermanentMic()
            mainHandler.removeCallbacks(restartFallbackRecognizerRunnable)
            mainHandler.removeCallbacks(listeningWatchdogRunnable)
            stopFallbackRecognizerOnly()
            updateMicVisual()
            showBubble("Mic band kiya! Chalu karne ke liye '🎤 OFF' dabao.", Color.parseColor("#64748B"))
        } else {
            continuousMicEnabled = true
            if (isSpeaking) stopSpeakingOnly()
            updateMicVisual()
            startListeningEngine()
            showBubble("Permanent LIVE Mic ON! Seedha bolo Boss.", Color.parseColor("#34D399"))
        }
    }

    private fun startListeningEngine() {
        if (isServiceDestroyed || !continuousMicEnabled) return

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            continuousMicEnabled = false
            updateMicVisual()
            showBubble("Mic permission allow karo Boss (ya Root Auto-Setup dabao)!", Color.parseColor("#FB7185"))
            return
        }

        if (hasGeminiKey()) {
            stopFallbackRecognizerOnly()
            startPermanentAudioRecordMic()
        } else {
            stopPermanentMic()
            scheduleFallbackRecognizer(250L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPermanentAudioRecordMic() {
        if (permanentMicRunning.get()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            scheduleFallbackRecognizer(300L)
            return
        }
        val bufferSize = minBuf.coerceAtLeast(16_000)

        var record: AudioRecord? = null
        try {
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                record = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                scheduleFallbackRecognizer(300L)
                return
            }

            if (AcousticEchoCanceler.isAvailable()) {
                try {
                    echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                        enabled = true
                    }
                } catch (_: Exception) {
                }
            }

            record.startRecording()
        } catch (_: Exception) {
            try {
                record?.release()
            } catch (_: Exception) {
            }
            scheduleFallbackRecognizer(500L)
            return
        }

        audioRecord = record
        permanentMicRunning.set(true)
        updateMicVisual()

        permanentMicThread = Thread {
            val frameBuf = ByteArray(FRAME_BYTES)
            val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_FRAMES + 1)
            val utterance = ByteArrayOutputStream()

            var noiseFloor = 260.0
            var inUtterance = false
            var triggerCount = 0
            var silentCount = 0
            var voicedCount = 0
            var totalFrames = 0

            while (permanentMicRunning.get() && !isServiceDestroyed && continuousMicEnabled) {
                val activeRec = audioRecord ?: break
                val readCount = try {
                    activeRec.read(frameBuf, 0, FRAME_BYTES)
                } catch (_: Exception) {
                    -1
                }

                if (readCount <= 0) {
                    try {
                        Thread.sleep(60L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                // Keep AudioRecord permanently open, simply ignore frames while speaking/processing/typing
                val ignoreFrames = isSpeaking || isProcessingQuery || isChatOpen ||
                    System.currentTimeMillis() < postSpeechCooldownUntilMs
                if (ignoreFrames) {
                    if (inUtterance) {
                        inUtterance = false
                        utterance.reset()
                        preRoll.clear()
                        triggerCount = 0
                        silentCount = 0
                        voicedCount = 0
                        totalFrames = 0
                        isUserSpeakingVad = false
                        mainHandler.post {
                            if (!isSpeaking) waveContainer.visibility = View.INVISIBLE
                            updateMicVisual()
                        }
                    }
                    continue
                }

                val rms = computePcmRms(frameBuf, readCount)
                val speechThreshold = (noiseFloor * 2.9).coerceAtLeast(750.0)
                val isVoiceFrame = rms >= speechThreshold

                val frameCopy = frameBuf.copyOf(readCount)

                if (!inUtterance) {
                    // Track room background noise slowly so VAD adapts automatically
                    if (!isVoiceFrame) {
                        noiseFloor = (noiseFloor * 0.96 + rms * 0.04).coerceIn(120.0, 1800.0)
                    }

                    preRoll.addLast(frameCopy)
                    while (preRoll.size > PRE_ROLL_FRAMES) {
                        preRoll.removeFirst()
                    }

                    if (isVoiceFrame) {
                        triggerCount++
                        if (triggerCount >= START_TRIGGER_FRAMES) {
                            inUtterance = true
                            isUserSpeakingVad = true
                            utterance.reset()
                            for (past in preRoll) {
                                utterance.write(past)
                            }
                            preRoll.clear()
                            voicedCount = triggerCount
                            silentCount = 0
                            totalFrames = 0
                            mainHandler.post {
                                auraView.background = createRadialAura("#77F472B6")
                                auraView.alpha = 0.60f
                                waveContainer.visibility = View.VISIBLE
                                updateMicVisual()
                            }
                        }
                    } else {
                        triggerCount = 0
                    }
                } else {
                    utterance.write(frameCopy)
                    totalFrames++

                    if (isVoiceFrame) {
                        voicedCount++
                        silentCount = 0
                    } else {
                        silentCount++
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastRmsUpdateMs > 90L) {
                        lastRmsUpdateMs = now
                        val norm = ((rms - noiseFloor) / 2800.0).toFloat().coerceIn(0.20f, 1f)
                        mainHandler.post {
                            if (isUserSpeakingVad && !isSpeaking) {
                                updateWaveBars(speaking = false, rmsNormalized = norm)
                            }
                        }
                    }

                    if (silentCount >= END_SILENCE_FRAMES || totalFrames >= MAX_UTTERANCE_FRAMES) {
                        val pcmBytes = utterance.toByteArray()
                        val hadEnoughSpeech = voicedCount >= MIN_VOICED_FRAMES
                        utterance.reset()
                        preRoll.clear()
                        inUtterance = false
                        isUserSpeakingVad = false
                        triggerCount = 0
                        silentCount = 0
                        voicedCount = 0
                        totalFrames = 0

                        mainHandler.post {
                            if (!isSpeaking) {
                                waveContainer.visibility = View.INVISIBLE
                                auraView.alpha = 0.22f
                            }
                            updateMicVisual()
                        }

                        if (hadEnoughSpeech && pcmBytes.size >= 4000) {
                            val wavBytes = ChikuBrain.wrapPcmAsWav(pcmBytes, SAMPLE_RATE)
                            handleRecordedAudio(wavBytes)
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "chiku-permanent-mic"
            start()
        }
    }

    private fun computePcmRms(buf: ByteArray, length: Int): Double {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0.0
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
            i += 2
        }
        return sqrt(sumSq / sampleCount)
    }

    private fun handleRecordedAudio(wavBytes: ByteArray) {
        isProcessingQuery = true
        mainHandler.post {
            showBubble("Sun rahi hoon... ✨", Color.parseColor("#A78BFA"))
            updateMicVisual()
        }

        serviceScope.launch {
            val transcript = try {
                ChikuBrain.transcribeAudio(this@ChikuOverlayService, wavBytes)
            } catch (_: Exception) {
                null
            }

            if (isServiceDestroyed) {
                isProcessingQuery = false
                return@launch
            }

            if (transcript.isNullOrBlank()) {
                isProcessingQuery = false
                showBubble(lastSpokenReply, Color.parseColor("#38BDF8"))
                updateMicVisual()
                return@launch
            }

            handleUserPrompt(transcript)
        }
    }

    private fun stopPermanentMic() {
        permanentMicRunning.set(false)
        isUserSpeakingVad = false
        try {
            permanentMicThread?.interrupt()
        } catch (_: Exception) {
        }
        permanentMicThread = null

        try {
            echoCanceler?.release()
        } catch (_: Exception) {
        }
        echoCanceler = null

        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        if (!isSpeaking && ::waveContainer.isInitialized && ::auraView.isInitialized) {
            mainHandler.post {
                waveContainer.visibility = View.INVISIBLE
                auraView.alpha = 0.22f
            }
        }
    }

    // ---------- FALLBACK SPEECH RECOGNIZER (ONLY WHEN NO GEMINI API KEY) ----------

    private fun scheduleFallbackRecognizer(delayMs: Long) {
        if (isServiceDestroyed || !continuousMicEnabled || hasGeminiKey() ||
            isSpeaking || isProcessingQuery || isChatOpen
        ) return
        mainHandler.removeCallbacks(restartFallbackRecognizerRunnable)
        mainHandler.postDelayed(restartFallbackRecognizerRunnable, delayMs)
    }

    private fun startFallbackSpeechRecognizer() {
        if (isServiceDestroyed || !continuousMicEnabled || hasGeminiKey() ||
            isSpeaking || isProcessingQuery || isChatOpen
        ) return

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            continuousMicEnabled = false
            updateMicVisual()
            showBubble("Voice engine nahi mila — 💬 se type karo!", Color.parseColor("#FBBF24"))
            return
        }

        stopFallbackRecognizerOnly()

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
                        override fun onBeginningOfSpeech() { resetListeningWatchdog() }
                        override fun onRmsChanged(rmsdB: Float) {
                            val now = System.currentTimeMillis()
                            if (now - lastRmsUpdateMs > 90L && isListening && !isSpeaking) {
                                lastRmsUpdateMs = now
                                updateWaveBars(speaking = false, rmsNormalized = ((rmsdB + 2f) / 12f).coerceIn(0.18f, 1f))
                            }
                        }
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() { resetListeningWatchdog() }
                        override fun onError(error: Int) {
                            isListening = false
                            mainHandler.removeCallbacks(listeningWatchdogRunnable)
                            updateMicVisual()
                            if (!continuousMicEnabled || hasGeminiKey() || isSpeaking || isProcessingQuery || isChatOpen || isServiceDestroyed) return
                            val retry = when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 450L
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1100L
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                    continuousMicEnabled = false
                                    updateMicVisual()
                                    return
                                }
                                else -> 1200L
                            }
                            scheduleFallbackRecognizer(retry)
                        }
                        override fun onResults(results: Bundle?) {
                            isListening = false
                            mainHandler.removeCallbacks(listeningWatchdogRunnable)
                            updateMicVisual()
                            val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                            if (!spoken.isNullOrEmpty()) handleUserPrompt(spoken)
                            else scheduleFallbackRecognizer(450L)
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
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
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L)
                }
                speechRecognizer?.startListening(intent)
                resetListeningWatchdog()
            } catch (_: Exception) {
                isListening = false
                updateMicVisual()
                scheduleFallbackRecognizer(1200L)
            }
        }
    }

    private fun resetListeningWatchdog() {
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        mainHandler.postDelayed(listeningWatchdogRunnable, LISTENING_WATCHDOG_MS)
    }

    private fun stopFallbackRecognizerOnly() {
        isListening = false
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    private fun updateMicVisual() {
        mainHandler.post {
            if (!::micBtn.isInitialized) return@post
            when {
                !continuousMicEnabled -> {
                    micBtn.text = "🎤 OFF"
                    micBtn.background = createMicPillBackground("#475569")
                }
                isSpeaking -> {
                    micBtn.text = "🔊 TALK"
                    micBtn.background = createMicPillBackground("#0284C7")
                }
                isUserSpeakingVad -> {
                    micBtn.text = "● HEAR"
                    micBtn.background = createMicPillBackground("#EC4899")
                }
                permanentMicRunning.get() -> {
                    micBtn.text = "● LIVE"
                    micBtn.background = createMicPillBackground("#16A34A")
                }
                isListening -> {
                    micBtn.text = "● LIVE"
                    micBtn.background = createMicPillBackground("#EC4899")
                }
                else -> {
                    micBtn.text = "🎤 LIVE"
                    micBtn.background = createMicPillBackground("#16A34A")
                }
            }
        }
    }

    // ---------- QUERY & REALISTIC HUMAN VOICE (GEMINI 3.8 TTS + LOCAL HD FALLBACK) ----------

    private fun handleUserPrompt(prompt: String) {
        isProcessingQuery = true
        mainHandler.removeCallbacks(restartFallbackRecognizerRunnable)
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        stopFallbackRecognizerOnly()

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
            if (!::bubbleView.isInitialized) return@post
            bubbleView.text = text
            bubbleView.background = createBubbleBackground(borderColor)
        }
    }

    private fun speakOut(rawText: String) {
        val speechText = rawText
            .replace(Regex("[^\\p{L}\\p{N}\\p{M}\\s.,!?':;/%-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (speechText.isEmpty()) {
            finishSpeakingAndResume()
            return
        }

        // Cancel any previous playback cleanly & pause roaming politely while talking
        val myGen = speechGeneration.incrementAndGet()
        releaseMediaPlayerOnly()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        pauseRoaming()

        if (!hasGeminiKey()) {
            mainHandler.removeCallbacks(restartFallbackRecognizerRunnable)
            stopFallbackRecognizerOnly()
        }

        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            showBubble("$rawText\n(Media volume 0 hai Boss!)", Color.parseColor("#FBBF24"))
        }

        isSpeaking = true
        updateMicVisual()
        startTalkingAnimation()

        // Try Gemini 3.8 HD Human-like AI Voice first (if enabled & API key saved)
        val prefs = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
        val wantAiVoice = prefs.getBoolean(ChikuBrain.KEY_AI_VOICE_ENABLED, true)

        if (wantAiVoice && hasGeminiKey()) {
            mainHandler.removeCallbacks(speechWatchdogRunnable)
            mainHandler.postDelayed(speechWatchdogRunnable, 12_000L)

            serviceScope.launch {
                val wavBytes = ChikuBrain.synthesizeSpeechWav(this@ChikuOverlayService, speechText)
                if (isServiceDestroyed || myGen != speechGeneration.get()) return@launch

                if (wavBytes != null) {
                    val played = playWavBytes(wavBytes, myGen)
                    if (played) return@launch
                }

                // Seamless fallback to Natural Local Google HD TTS if AI TTS fails/offline
                speakWithNaturalLocalTts(speechText, myGen)
            }
        } else {
            speakWithNaturalLocalTts(speechText, myGen)
        }
    }

    private fun playWavBytes(wavBytes: ByteArray, gen: Int): Boolean {
        return try {
            activeTempAudioFile?.delete()
            val tempFile = File(cacheDir, "chiku_tts_$gen.wav")
            FileOutputStream(tempFile).use { it.write(wavBytes) }
            activeTempAudioFile = tempFile

            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(tempFile.absolutePath)
                setOnCompletionListener {
                    mainHandler.post {
                        if (gen == speechGeneration.get()) {
                            releaseMediaPlayerOnly()
                            finishSpeakingAndResume()
                        }
                    }
                }
                setOnErrorListener { _, _, _ ->
                    mainHandler.post {
                        if (gen == speechGeneration.get()) {
                            releaseMediaPlayerOnly()
                            finishSpeakingAndResume()
                        }
                    }
                    true
                }
                prepare()
            }
            mediaPlayer = mp

            val durationMs = mp.duration.takeIf { it > 0 }?.toLong() ?: 8000L
            mainHandler.removeCallbacks(speechWatchdogRunnable)
            mainHandler.postDelayed(speechWatchdogRunnable, (durationMs + 2000L).coerceIn(3000L, 25_000L))
            mp.start()
            true
        } catch (_: Exception) {
            releaseMediaPlayerOnly()
            false
        }
    }

    private fun releaseMediaPlayerOnly() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        try {
            activeTempAudioFile?.delete()
        } catch (_: Exception) {
        }
        activeTempAudioFile = null
    }

    private fun speakWithNaturalLocalTts(speechText: String, gen: Int) {
        if (isServiceDestroyed || gen != speechGeneration.get()) return

        if (!ttsReady || tts == null) {
            pendingLocalSpeechText = speechText
            mainHandler.removeCallbacks(speechWatchdogRunnable)
            mainHandler.postDelayed(speechWatchdogRunnable, 2800L)
            return
        }

        val engine = tts ?: return
        val hasDevanagari = speechText.any { it in '\u0900'..'\u097F' }
        applyNaturalLocalTtsVoice(engine, forceHindi = hasDevanagari)

        val watchdogMs = (speechText.length * 110L).coerceIn(3200L, 18_000L)
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        mainHandler.postDelayed(speechWatchdogRunnable, watchdogMs)

        try {
            val uid = "chiku_local_$gen"
            val result = engine.speak(speechText, TextToSpeech.QUEUE_FLUSH, null, uid)
            if (result == TextToSpeech.ERROR) {
                finishSpeakingAndResume()
            }
        } catch (_: Exception) {
            finishSpeakingAndResume()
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
            // Natural adult female voice tuning (no cartoon squeak!)
            engine.setPitch(0.96f)
            engine.setSpeechRate(0.94f)
            applyNaturalLocalTtsVoice(engine, forceHindi = false)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        if (!isServiceDestroyed) {
                            isSpeaking = true
                            updateMicVisual()
                            if (::bubbleView.isInitialized) {
                                bubbleView.background = createBubbleBackground(Color.parseColor("#22D3EE"))
                            }
                            startTalkingAnimation()
                        }
                    }
                }
                override fun onDone(utteranceId: String?) {
                    mainHandler.post { finishSpeakingAndResume() }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post { finishSpeakingAndResume() }
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    mainHandler.post { finishSpeakingAndResume() }
                }
            })
            ttsReady = true

            val queued = pendingLocalSpeechText
            pendingLocalSpeechText = null
            if (!queued.isNullOrBlank()) {
                speakWithNaturalLocalTts(queued, speechGeneration.get())
            }
        } else if (!triedDefaultTts) {
            initLocalTts(preferGoogleEngine = false)
        } else {
            ttsReady = false
        }
    }

    private fun applyNaturalLocalTtsVoice(engine: TextToSpeech, forceHindi: Boolean) {
        val savedPref = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(ChikuBrain.KEY_VOICE_LANG, "en-IN") ?: "en-IN"
        val wantHindi = forceHindi || savedPref == "hi-IN"
        val targetTag = if (wantHindi) "hi-IN" else "en-IN"
        if (currentTtsLocaleTag == targetTag) return

        val targetLang = if (wantHindi) "hi" else "en"
        val preferredLocale = Locale.Builder().setLanguage(targetLang).setRegion("IN").build()

        // Pick the highest-quality voice installed on the device (prefer local HD -> network HD -> normal)
        val bestVoice: Voice? = try {
            val candidates = engine.voices?.filter { v ->
                v.locale?.language.equals(targetLang, ignoreCase = true)
            }.orEmpty()

            candidates.maxByOrNull { v ->
                var score = v.quality * 10
                if (v.locale?.country.equals("IN", ignoreCase = true)) score += 250
                if (!v.isNetworkConnectionRequired && v.quality >= Voice.QUALITY_HIGH) score += 80
                val n = v.name.lowercase(Locale.US)
                if (n.contains("female") || n.contains("hia") || n.contains("hid") ||
                    n.contains("ena") || n.contains("enc") || n.contains("ene")
                ) {
                    score += 40
                }
                score
            }
        } catch (_: Exception) {
            null
        }

        if (bestVoice != null) {
            try {
                engine.voice = bestVoice
            } catch (_: Exception) {
                engine.language = preferredLocale
            }
        } else {
            val res = engine.setLanguage(preferredLocale)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.language = Locale.getDefault()
            }
        }
        currentTtsLocaleTag = targetTag
    }

    private fun stopSpeakingOnly() {
        speechGeneration.incrementAndGet()
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        releaseMediaPlayerOnly()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        isSpeaking = false
        stopTalkingAnimation()
        updateMicVisual()
    }

    private fun finishSpeakingAndResume() {
        if (isServiceDestroyed) return
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        isSpeaking = false
        postSpeechCooldownUntilMs = System.currentTimeMillis() + 450L
        stopTalkingAnimation()
        if (::bubbleView.isInitialized) {
            bubbleView.background = createBubbleBackground(Color.parseColor("#38BDF8"))
        }
        updateMicVisual()

        if (continuousMicEnabled && !hasGeminiKey() && !isProcessingQuery && !isChatOpen) {
            scheduleFallbackRecognizer(420L)
        }
        if (roamingEnabled && !isDragging && !isChatOpen) {
            scheduleNextRoam(1400L)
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
            .setContentText("Roaming, realistic voice & permanent live mic active!")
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
        speechGeneration.incrementAndGet()
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        pauseRoaming()
        idleAnimators.forEach { it.cancel() }
        idleAnimators.clear()
        talkAnimators.forEach { it.cancel() }
        talkAnimators.clear()

        stopPermanentMic()
        stopFallbackRecognizerOnly()
        releaseMediaPlayerOnly()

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
