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
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.inputmethod.EditorInfo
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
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

        private const val TAG = "ChikuOverlay"
        private const val GOOGLE_TTS_PKG = "com.google.android.tts"
        private const val LISTENING_WATCHDOG_MS = 12_000L
        private const val PROACTIVE_IDLE_MS = 25_000L

        private const val SAMPLE_RATE = 16_000
        private const val FRAME_SAMPLES = 320
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val PRE_ROLL_FRAMES = 10
        private const val START_TRIGGER_FRAMES = 1
        private const val END_SILENCE_FRAMES = 6
        private const val MIN_VOICED_FRAMES = 2
        private const val MAX_UTTERANCE_FRAMES = 160
    }

    private lateinit var windowManager: WindowManager
    private lateinit var rootContainer: LinearLayout
    private lateinit var bubbleView: TextView
    private lateinit var waveContainer: LinearLayout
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

    @Volatile private var continuousMicEnabled = true
    @Volatile private var roamingEnabled = true
    @Volatile private var isDragging = false
    @Volatile private var isExecutingAction = false
    @Volatile private var isListening = false
    @Volatile private var isUserSpeakingVad = false
    @Volatile private var isSpeaking = false
    @Volatile private var isProcessingQuery = false
    @Volatile private var isChatOpen = false
    @Volatile private var isServiceDestroyed = false
    @Volatile private var postSpeechCooldownUntilMs = 0L
    @Volatile private var lastInteractionTimeMs = System.currentTimeMillis()

    private val permanentMicRunning = AtomicBoolean(false)
    private var permanentMicThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    private var speechRecognizer: SpeechRecognizer? = null

    private val speechGeneration = AtomicInteger(0)
    private var mediaPlayer: MediaPlayer? = null
    private var activeTempAudioFile: File? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var triedDefaultTts = false
    private var currentTtsLocaleTag = ""
    private var pendingLocalSpeechText: String? = null
    private var lastSpokenReply: String = "Hello Boss! Chiku live hai!"

    private var facingLeft = false
    private lateinit var chikuBrainInstance: ChikuBrain
    private var isFirstChunkOfReply = true

    private val proactiveLines = listOf(
        "Oye Boss, bilkul shant ho gaye? Sab theek hai na?",
        "Kya hua, koi help chahiye kya?",
        "Bore ho rahi hoon main, kuch baat karo na!",
        "Koi app kholna ho ya kuch kaam ho to batao!"
    )

    private val proactiveRunnable = object : Runnable {
        override fun run() {
            if (isServiceDestroyed) return
            val idle = System.currentTimeMillis() - lastInteractionTimeMs
            if (!isSpeaking && !isProcessingQuery && !isExecutingAction && !isChatOpen && idle >= PROACTIVE_IDLE_MS) {
                lastInteractionTimeMs = System.currentTimeMillis()
                val line = proactiveLines.random()
                lastSpokenReply = line
                speakOut(line)
            }
            mainHandler.postDelayed(this, 6000L)
        }
    }

    private val nextRoamRunnable = Runnable {
        if (!isServiceDestroyed && roamingEnabled && !isDragging && !isExecutingAction && !isChatOpen && !isSpeaking) {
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
            scheduleFallbackRecognizer(120L)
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

            mainHandler.postDelayed(this, Random.nextLong(75L, 115L))
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this

        serviceScope.launch(Dispatchers.IO) {
            ChikuSystemAccess.grantAllSystemPermissions(this@ChikuOverlayService)
        }

        startForegroundNotification()

        val prefs = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
        roamingEnabled = prefs.getBoolean(ChikuBrain.KEY_ROAMING_ENABLED, true)

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        loadAvatarBitmaps()

        buildOverlayUI()
        attachDragAndTapListener()
        startIdleAnimations()
        initLocalTts(preferGoogleEngine = true)

        val savedKey = prefs.getString(ChikuBrain.KEY_GEMINI_API, "")?.trim().orEmpty()
        chikuBrainInstance = ChikuBrain(this, savedKey)

        mainHandler.postDelayed({
            if (isServiceDestroyed) return@postDelayed
            lastInteractionTimeMs = System.currentTimeMillis()
            val greeting = "Hello Boss! Chiku ready hai, ab main aur fast aur smart ho gayi hoon."
            lastSpokenReply = greeting
            speakOut(greeting)
            startListeningEngine()
            if (roamingEnabled) {
                scheduleNextRoam(2200L)
            }
            mainHandler.postDelayed(proactiveRunnable, PROACTIVE_IDLE_MS)
        }, 450L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    fun scrollAndClickTarget(targetName: String) {
        if (isServiceDestroyed || isExecutingAction) return
        isExecutingAction = true
        lastInteractionTimeMs = System.currentTimeMillis()
        pauseRoaming()

        serviceScope.launch(Dispatchers.IO) {
            try {
                val acc = ChikuAccessibilityService.instance
                val metrics = resources.displayMetrics
                val w = metrics.widthPixels
                val h = metrics.heightPixels
                val overlayW = dp(144)
                val overlayH = dp(176)

                var found: Pair<Int, Int>? = acc?.findNodeCenter(targetName)
                var attempts = 0

                while (found == null && attempts < 4 && !isServiceDestroyed) {
                    val useHorizontal = attempts < 3
                    if (useHorizontal) {
                        val y = (h * 0.50f).toInt()
                        val startX = (w * 0.82f).toInt()
                        val endX = (w * 0.18f).toInt()
                        moveAvatarSmoothly(startX - overlayW / 2, y - overlayH / 2, 220L)
                        delay(240L)
                        moveAvatarSmoothly(endX - overlayW / 2, y - overlayH / 2, 280L)
                        ChikuSystemAccess.swipeScreen(startX, y, endX, y, 280)
                    } else {
                        val x = (w * 0.50f).toInt()
                        val startY = (h * 0.72f).toInt()
                        val endY = (h * 0.30f).toInt()
                        moveAvatarSmoothly(x - overlayW / 2, startY - overlayH / 2, 220L)
                        delay(240L)
                        moveAvatarSmoothly(x - overlayW / 2, endY - overlayH / 2, 280L)
                        ChikuSystemAccess.swipeScreen(x, startY, x, endY, 280)
                    }
                    delay(480L)
                    found = acc?.findNodeCenter(targetName)
                    attempts++
                }

                if (found != null && !isServiceDestroyed) {
                    val (tx, ty) = found
                    moveAvatarSmoothly(
                        (tx - overlayW / 2).coerceIn(0, (w - overlayW).coerceAtLeast(0)),
                        (ty - overlayH / 2).coerceIn(0, (h - overlayH).coerceAtLeast(0)),
                        280L
                    )
                    delay(300L)

                    mainHandler.post {
                        avatarView.animate()
                            .scaleX(0.84f).scaleY(0.84f)
                            .setDuration(90L)
                            .withEndAction {
                                avatarView.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                            }
                            .start()
                    }
                    delay(90L)

                    if (!ChikuSystemAccess.tapScreen(tx, ty)) {
                        acc?.performTap(tx.toFloat(), ty.toFloat())
                    }
                }
            } finally {
                isExecutingAction = false
                if (roamingEnabled && !isDragging && !isChatOpen && !isSpeaking) {
                    scheduleNextRoam(1600L)
                }
            }
        }
    }

    private fun moveAvatarSmoothly(targetX: Int, targetY: Int, durationMs: Long) {
        mainHandler.post {
            if (isServiceDestroyed || !::rootContainer.isInitialized) return@post
            val startX = params.x
            val startY = params.y
            val dx = targetX - startX
            if (abs(dx) > dp(16)) {
                facingLeft = dx < 0
                avatarView.animate().rotationY(if (facingLeft) 180f else 0f).setDuration(150L).withLayer().start()
            }

            roamAnimator?.cancel()
            roamAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { anim ->
                    if (isServiceDestroyed) {
                        anim.cancel()
                        return@addUpdateListener
                    }
                    val f = anim.animatedValue as Float
                    params.x = (startX + (targetX - startX) * f).toInt()
                    params.y = (startY + (targetY - startY) * f).toInt()
                    safeUpdateLayout()
                }
                start()
            }
        }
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
            lastInteractionTimeMs = System.currentTimeMillis()
            lastSpokenReply = message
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
                    scheduleFallbackRecognizer(150L)
                }
            }
        }
    }

    fun refreshRoamingSetting() {
        mainHandler.post {
            if (isServiceDestroyed) return@post
            val prefs = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
            roamingEnabled = prefs.getBoolean(ChikuBrain.KEY_ROAMING_ENABLED, true)
            if (roamingEnabled && !isDragging && !isExecutingAction && !isChatOpen && !isSpeaking) {
                scheduleNextRoam(400L)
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
        } catch (e: Exception) {
            Log.e(TAG, "TTS init failed: ${e.message}")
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
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }

        bubbleView = TextView(this).apply { visibility = View.GONE }
        waveContainer = LinearLayout(this).apply { visibility = View.GONE }
        auraView = View(this).apply { visibility = View.GONE }
        micBtn = TextView(this).apply { visibility = View.GONE }
        roamBtn = TextView(this).apply { visibility = View.GONE }
        chatRow = LinearLayout(this).apply { visibility = View.GONE }
        chatInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            visibility = View.GONE
        }

        avatarStage = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }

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
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (resources.displayMetrics.widthPixels * 0.36f).toInt()
            y = (resources.displayMetrics.heightPixels * 0.28f).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        val attachOverlayTask = object : Runnable {
            override fun run() {
                if (isServiceDestroyed) return
                try {
                    windowManager.addView(rootContainer, params)
                } catch (e: WindowManager.BadTokenException) {
                    mainHandler.removeCallbacks(this)
                    mainHandler.postDelayed(this, 150L)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to add overlay: ${e.message}")
                    stopSelf()
                }
            }
        }
        mainHandler.postDelayed(attachOverlayTask, 250L)
    }

    private fun scheduleNextRoam(delayMs: Long) {
        mainHandler.removeCallbacks(nextRoamRunnable)
        if (!isServiceDestroyed && roamingEnabled && !isDragging && !isExecutingAction && !isChatOpen && !isSpeaking) {
            mainHandler.postDelayed(nextRoamRunnable, delayMs)
        }
    }

    private fun pauseRoaming() {
        mainHandler.removeCallbacks(nextRoamRunnable)
        roamAnimator?.cancel()
        roamAnimator = null
    }

    private fun performNextRoamStep() {
        if (isServiceDestroyed || !roamingEnabled || isDragging || isExecutingAction || isChatOpen || isSpeaking) return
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
                    .setDuration(200L)
                    .withLayer()
                    .start()
            }
        }

        val dist = hypot(dx.toFloat(), (targetY - startY).toFloat())
        val speedPxPerSec = dp(115).toFloat().coerceAtLeast(220f)
        val durationMs = ((dist / speedPxPerSec) * 1000f).toLong().coerceIn(1100L, 2900L)

        roamAnimator?.cancel()
        roamAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                if (isServiceDestroyed || !roamingEnabled || isDragging || isExecutingAction || isChatOpen || isSpeaking) {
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
                        !isDragging && !isExecutingAction && !isChatOpen && !isSpeaking
                    ) {
                        scheduleNextRoam(Random.nextLong(1600L, 3800L))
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
                        lastInteractionTimeMs = System.currentTimeMillis()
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
                        if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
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
                                postSpeechCooldownUntilMs = System.currentTimeMillis() + 30L
                            }
                            if (!continuousMicEnabled) {
                                continuousMicEnabled = true
                                startListeningEngine()
                            }
                        }
                        if (roamingEnabled && !isExecutingAction && !isChatOpen && !isSpeaking) {
                            scheduleNextRoam(if (wasDrag) 2600L else 1400L)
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
            duration = 2000L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val swayAnim = ObjectAnimator.ofFloat(avatarStage, "rotation", -1.4f, 1.4f).apply {
            duration = 2800L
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
            duration = 170L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val talkScaleY = ObjectAnimator.ofFloat(avatarView, "scaleY", 0.985f, 1.045f).apply {
            duration = 170L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
        val talkScaleX = ObjectAnimator.ofFloat(avatarView, "scaleX", 1.01f, 0.99f).apply {
            duration = 170L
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

    private fun startListeningEngine() {
        if (isServiceDestroyed || !continuousMicEnabled) return

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "RECORD_AUDIO permission not granted")
            continuousMicEnabled = false
            return
        }

        if (hasGeminiKey()) {
            stopFallbackRecognizerOnly()
            startPermanentAudioRecordMic()
        } else {
            stopPermanentMic()
            scheduleFallbackRecognizer(100L)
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
            scheduleFallbackRecognizer(150L)
            return
        }
        val bufferSize = minBuf.coerceAtLeast(8_192)

        var record: AudioRecord? = null
        try {
            record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                Log.e(TAG, "AudioRecord failed to initialize")
                scheduleFallbackRecognizer(150L)
                return
            }

            record.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord start error: ${e.message}")
            try {
                record?.release()
            } catch (_: Exception) {
            }
            scheduleFallbackRecognizer(250L)
            return
        }

        audioRecord = record
        permanentMicRunning.set(true)

        permanentMicThread = Thread {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {
            }

            val frameBuf = ByteArray(FRAME_BYTES)
            val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_FRAMES + 1)
            val utterance = ByteArrayOutputStream(32_768)

            var noiseFloor = 120.0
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
                        Thread.sleep(5L)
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
                val speechThreshold = (noiseFloor * 1.65).coerceIn(220.0, 460.0)
                val isVoiceFrame = rms >= speechThreshold

                val frameCopy = frameBuf.copyOf(readCount)

                if (!inUtterance) {
                    if (!isVoiceFrame) {
                        noiseFloor = (noiseFloor * 0.95 + rms * 0.05).coerceIn(70.0, 280.0)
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
                            lastInteractionTimeMs = System.currentTimeMillis()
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

                        if (hadEnoughSpeech && pcmBytes.size >= 1280) {
                            val wavBytes = ChikuBrain.wrapPcmAsWav(pcmBytes, SAMPLE_RATE)
                            handleRecordedAudio(wavBytes)
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "chiku-rt-mic"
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
        serviceScope.launch(Dispatchers.IO) {
            val transcript = try {
                ChikuBrain.transcribeAudio(this@ChikuOverlayService, wavBytes)
            } catch (e: Exception) {
                Log.e(TAG, "transcribeAudio exception: ${e.message}")
                null
            }

            if (isServiceDestroyed || transcript.isNullOrBlank()) {
                isProcessingQuery = false
                return@launch
            }

            Log.d(TAG, "Heard: $transcript")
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
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
    }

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
                        override fun onBeginningOfSpeech() {
                            lastInteractionTimeMs = System.currentTimeMillis()
                            resetListeningWatchdog()
                        }
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() { resetListeningWatchdog() }
                        override fun onError(error: Int) {
                            isListening = false
                            mainHandler.removeCallbacks(listeningWatchdogRunnable)
                            if (!continuousMicEnabled || hasGeminiKey() || isSpeaking || isProcessingQuery || isChatOpen || isServiceDestroyed) return
                            val retry = when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 120L
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 400L
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                    continuousMicEnabled = false
                                    return
                                }
                                else -> 500L
                            }
                            scheduleFallbackRecognizer(retry)
                        }
                        override fun onResults(results: Bundle?) {
                            isListening = false
                            mainHandler.removeCallbacks(listeningWatchdogRunnable)
                            val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                            if (!spoken.isNullOrEmpty()) handleUserPrompt(spoken)
                            else scheduleFallbackRecognizer(120L)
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
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 220L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 380L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 300L)
                }
                speechRecognizer?.startListening(intent)
                resetListeningWatchdog()
            } catch (_: Exception) {
                isListening = false
                scheduleFallbackRecognizer(500L)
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

    private fun handleUserPrompt(prompt: String) {
        lastInteractionTimeMs = System.currentTimeMillis()
        isProcessingQuery = true
        isFirstChunkOfReply = true
        mainHandler.removeCallbacks(restartFallbackRecognizerRunnable)
        mainHandler.removeCallbacks(listeningWatchdogRunnable)
        stopFallbackRecognizerOnly()

        val lower = prompt.lowercase().trim()
        val openTarget = extractOpenTarget(lower)

        if (openTarget != null) {
            serviceScope.launch(Dispatchers.IO) {
                mainHandler.post { speakOut("Chaliye, $openTarget khol rahi hoon!") }
                scrollAndClickTarget(openTarget)
                isProcessingQuery = false
            }
            return
        }

        if (hasGeminiKey() && ::chikuBrainInstance.isInitialized) {
            chikuBrainInstance.askStreaming(
                userText = prompt,
                onChunk = { chunk ->
                    if (!isServiceDestroyed && chunk.isNotBlank()) {
                        speakChunkFast(chunk, flushQueue = isFirstChunkOfReply)
                        isFirstChunkOfReply = false
                    }
                },
                onComplete = { reply ->
                    isProcessingQuery = false
                    applyMoodVoiceAndKinetic(reply.mood)
                    if (reply.actionTaken) {
                        speakOut(reply.text)
                        mainHandler.postDelayed({ moveToEmptySpotAndSit() }, 1000L)
                    } else if (!isSpeaking && reply.text.isNotBlank()) {
                        speakOut(reply.text)
                    }
                }
            )
        } else {
            serviceScope.launch(Dispatchers.IO) {
                val reply = try {
                    ChikuBrain.processQuery(this@ChikuOverlayService, prompt)
                } catch (_: Exception) {
                    "Phir se bolo Boss!"
                } finally {
                    isProcessingQuery = false
                }
                if (isServiceDestroyed) return@launch
                lastSpokenReply = reply
                mainHandler.post { speakOut(reply) }
            }
        }
    }

    private fun extractOpenTarget(text: String): String? {
        val prefixes = listOf("open ", "kholo ", "chalu karo ", "click ")
        val suffixes = listOf(" kholo", " open karo", " open", " par click karo", " click karo", " chalu karo")

        for (p in prefixes) {
            if (text.startsWith(p)) return text.removePrefix(p).trim().takeIf { it.isNotEmpty() }
        }
        for (s in suffixes) {
            if (text.endsWith(s)) return text.removeSuffix(s).trim().takeIf { it.isNotEmpty() }
        }
        return null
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
        startTalkingAnimation()

        speakWithNaturalLocalTts(speechText, myGen)
    }

    private fun speakChunkFast(rawChunk: String, flushQueue: Boolean) {
        val clean = rawChunk
            .replace(Regex("[^\\p{L}\\p{N}\\p{M}\\s.,!?':;/%-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty() || isServiceDestroyed) return

        val engine = tts
        if (engine == null || !ttsReady) {
            pendingLocalSpeechText = if (pendingLocalSpeechText.isNullOrBlank()) {
                clean
            } else {
                "$pendingLocalSpeechText $clean"
            }
            return
        }

        if (flushQueue) {
            speechGeneration.incrementAndGet()
            pauseRoaming()
            isSpeaking = true
            startTalkingAnimation()
        }

        val mode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val uid = "chiku_stream_${System.currentTimeMillis()}"
        engine.speak(clean, mode, null, uid)

        mainHandler.removeCallbacks(speechWatchdogRunnable)
        mainHandler.postDelayed(speechWatchdogRunnable, 10_000L)
    }

    private fun applyMoodVoiceAndKinetic(mood: ChikuMood) {
        mainHandler.post {
            if (isServiceDestroyed || !::avatarView.isInitialized) return@post
            when (mood) {
                ChikuMood.HAPPY -> {
                    tts?.setPitch(1.24f)
                    tts?.setSpeechRate(1.12f)
                    avatarView.animate().rotation(10f).setDuration(140).withEndAction {
                        avatarView.animate().rotation(-10f).setDuration(140).withEndAction {
                            avatarView.animate().rotation(0f).setDuration(140).start()
                        }.start()
                    }.start()
                }
                ChikuMood.EXCITED -> {
                    tts?.setPitch(1.28f)
                    tts?.setSpeechRate(1.16f)
                    avatarView.animate().translationY(-dp(14).toFloat()).setDuration(160).withEndAction {
                        avatarView.animate().translationY(0f).setDuration(160).start()
                    }.start()
                }
                ChikuMood.FUNNY -> {
                    tts?.setPitch(1.22f)
                    tts?.setSpeechRate(1.10f)
                    avatarView.animate().rotationY(if (facingLeft) 160f else 20f).setDuration(180).withEndAction {
                        avatarView.animate().rotationY(if (facingLeft) 180f else 0f).setDuration(180).start()
                    }.start()
                }
                ChikuMood.CARING -> {
                    tts?.setPitch(1.12f)
                    tts?.setSpeechRate(1.02f)
                }
                ChikuMood.CURIOUS -> {
                    tts?.setPitch(1.20f)
                    tts?.setSpeechRate(1.06f)
                    avatarView.animate().rotation(-8f).setDuration(200).withEndAction {
                        avatarView.animate().rotation(0f).setDuration(200).start()
                    }.start()
                }
                ChikuMood.CALM -> {
                    tts?.setPitch(1.16f)
                    tts?.setSpeechRate(1.06f)
                }
            }
        }
    }

    private fun moveToEmptySpotAndSit() {
        val acc = ChikuAccessibilityService.instance ?: return
        val overlayW = dp(144)
        val overlayH = dp(176)
        val (tx, ty) = acc.findEmptySpot(overlayW, overlayH)
        moveAvatarSmoothly(tx, ty, 520L)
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
            mainHandler.postDelayed(speechWatchdogRunnable, 2000L)
            return
        }

        val engine = tts ?: return
        val hasDevanagari = speechText.any { it in '\u0900'..'\u097F' }
        applyNaturalLocalTtsVoice(engine, forceHindi = hasDevanagari)

        val watchdogMs = (speechText.length * 95L).coerceIn(2500L, 14_000L)
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        mainHandler.postDelayed(speechWatchdogRunnable, watchdogMs)

        try {
            val uid = "chiku_local_$gen"
            val result = engine.speak(speechText, TextToSpeech.QUEUE_FLUSH, null, uid)
            if (result == TextToSpeech.ERROR) {
                Log.e(TAG, "TTS speak returned ERROR")
                finishSpeakingAndResume()
            }
        } catch (e: Exception) {
            Log.e(TAG, "TTS speak exception: ${e.message}")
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
            engine.setPitch(1.18f)
            engine.setSpeechRate(1.10f)
            applyNaturalLocalTtsVoice(engine, forceHindi = false)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        if (!isServiceDestroyed) {
                            isSpeaking = true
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
            Log.e(TAG, "TTS initialization failed completely")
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
    }

    private fun finishSpeakingAndResume() {
        if (isServiceDestroyed) return
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        isSpeaking = false
        lastInteractionTimeMs = System.currentTimeMillis()
        postSpeechCooldownUntilMs = System.currentTimeMillis() + 30L
        stopTalkingAnimation()

        if (continuousMicEnabled && !hasGeminiKey() && !isProcessingQuery && !isChatOpen) {
            scheduleFallbackRecognizer(100L)
        }
        if (roamingEnabled && !isDragging && !isExecutingAction && !isChatOpen) {
            scheduleNextRoam(1200L)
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
            .setContentText("Ultra-fast voice, scroll & tap active!")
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
