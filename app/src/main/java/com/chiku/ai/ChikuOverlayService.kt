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
            startListeningEngine()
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
            setPadding(0, 0, 0, 0)
            setBackgroundColor(Color.TRANSPARENT)
        }

        // 1. Speech Bubble (Hidden — sirf girl sprite dikhegi)
        bubbleView = TextView(this).apply {
            text = ""
            visibility = View.GONE
        }

        // 2. Live Equalizer Wave Bar (Hidden)
        waveContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        // 3. Avatar Stage (Pure transparent girl sprite, no aura)
        avatarStage = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }

        auraView = View(this).apply {
            visibility = View.GONE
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
                setImageResource(android.R.mipmap.sym_def_app_icon)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "Chiku AI Avatar"
            cameraDistance = 8000f * resources.displayMetrics.density
        }
        avatarStage.addView(
            avatarView,
            FrameLayout.LayoutParams(dp(136), dp(172), Gravity.CENTER)
        )
        avatarView.post {
            avatarView.pivotX = avatarView.width * 0.5f
            avatarView.pivotY = avatarView.height * 0.90f
        }

        rootContainer.addView(avatarStage, LinearLayout.LayoutParams(dp(144), dp(176)))

        // 4. Hidden Control Pill references (logic safe, UI invisible)
        micBtn = TextView(this).apply { visibility = View.GONE }
        roamBtn = TextView(this).apply { visibility = View.GONE }
        chatRow = LinearLayout(this).apply { visibility = View.GONE }
        chatInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            visibility = View.GONE
        }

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

    private fun createRadialAura(centerHex: String) = GradientDrawable().apply {
        gradientType = GradientDrawable.RADIAL_GRADIENT
        gradientRadius = dp(72).toFloat()
        colors = intArrayOf(Color.parseColor(centerHex), Color.TRANSPARENT)
    }

    // ---------- AUTONOMOUS FREE ROAMING AROUND THE SCREEN ----------

    private fun updateRoamVisual() {
        // Hidden in sprite-only mode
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
        val overlayW = rootContainer.width.takeIf { it > 0 } ?: dp(144)
        val overlayH = rootContainer.height.takeIf { it > 0 } ?: dp(176)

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

        talkAnimators.addAll(listOf(bounceY, talkScaleY, talkScaleX))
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
        idleBitmap?.let {
            isMouthOpen = false
            avatarView.setImageBitmap(it)
        }
    }

    // ---------- PERMANENT ALWAYS-ON MIC (ZERO BEEP, ZERO CHALU-BAND!) ----------

    private fun startListeningEngine() {
        if (isServiceDestroyed || !continuousMicEnabled) return

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            continuousMicEnabled = false
            updateMicVisual()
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
                    }
                    continue
                }

                val rms = computePcmRms(frameBuf, readCount)
                val speechThreshold = (noiseFloor * 2.9).coerceAtLeast(750.0)
                val isVoiceFrame = rms >= speechThreshold

                val frameCopy = frameBuf.copyOf(readCount)

                if (!inUtterance) {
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
            return
        }

        stopFallbackRecognizerOnly()

        mainHandler.post {
            try {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            isListening = true
                            resetListeningWatchdog()
                        }
                        override fun onBeginningOfSpeech() { resetListeningWatchdog() }
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() { resetListeningWatchdog() }
                        override fun onError(error: Int) {
                            isListening = false
                            mainHandler.removeCallbacks(listeningWatchdogRunnable)
                            if (!continuousMicEnabled || hasGeminiKey() || isSpeaking || isProcessingQuery || isChatOpen || isServiceDestroyed) return
                            val retry = when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 450L
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1100L
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                    continuousMicEnabled = false
                                    return
                                }
                                else -> 1200L
                            }
                            scheduleFallbackRecognizer(retry)
                        }
                        override fun onResults(results: Bundle?) {
                            isListening = false
                            mainHandler.removeCallbacks(listeningWatchdogRunnable)
                            val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                            if (!spoken.isNullOrEmpty()) handleUserPrompt(spoken)
                            else scheduleFallbackRecognizer(450L)
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                            if (!partial.isNullOrBlank()) {
                                resetListeningWatchdog()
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
        // Hidden in sprite-only mode
    }

    // ---------- QUERY & REALISTIC HUMAN VOICE (GEMINI 3.8 TTS + LOCAL HD FALLBACK) ----------

    private fun handleUserPrompt(prompt: String) {
        isProcessingQuery = true
        mainHandler.removeCallbacks(restartFallbackRecognizerRunnable)
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        stopFallbackRecognizerOnly()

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
            speakOut(reply)
        }
    }

    private fun showBubble(text: String, borderColor: Int = Color.parseColor("#38BDF8")) {
        // Hidden in sprite-only mode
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

        isSpeaking = true
        updateMicVisual()
        startTalkingAnimation()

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
            engine.setPitch(0.96f)
            engine.setSpeechRate(0.94f)
            applyNaturalLocalTtsVoice(engine, forceHindi = false)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        if (!isServiceDestroyed) {
                            isSpeaking = true
                            updateMicVisual()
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
