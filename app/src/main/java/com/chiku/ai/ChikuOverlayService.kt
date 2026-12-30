package com.chiku.ai // Apna exact package name yahan rakhna

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import java.util.Locale
import java.util.UUID

enum class ChikuState {
    FLY,
    SIT,
    WAVE,
    THINK,
    LOOK_AROUND
}

class ChikuOverlayService : Service(), TextToSpeech.OnInitListener {

    companion object {
        private const val TAG = "ChikuOverlay"
        private const val CHANNEL_ID = "chiku_overlay_channel"
        private const val PROACTIVE_IDLE_MS = 25_000L
        private const val FAST_SILENCE_MS = 500L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var avatarView: TextView

    private lateinit var brain: ChikuBrain
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null

    private var currentState = ChikuState.FLY
    private var currentMood = ChikuMood.CALM
    private var isSpeaking = false
    private var isListening = false
    private var isProcessing = false
    private var lastInteractionTime = System.currentTimeMillis()
    private var isFirstChunkOfReply = true

    private val proactiveRunnable = object : Runnable {
        override fun run() {
            val idleTime = System.currentTimeMillis() - lastInteractionTime
            if (!isSpeaking && !isProcessing && idleTime >= PROACTIVE_IDLE_MS) {
                lastInteractionTime = System.currentTimeMillis()
                val proactive = brain.getProactiveLine()
                applyMoodVoiceAndMotion(proactive.mood)
                speakChunk(proactive.text, flushQueue = true)
            }
            mainHandler.postDelayed(this, 5000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundSafe()

        // Apni Gemini API key yahan pass karein (BuildConfig.GEMINI_API_KEY ya direct string)
        val apiKey = "YOUR_GEMINI_API_KEY"
        brain = ChikuBrain(this, apiKey)

        tts = TextToSpeech(this, this)
        setupOverlayView()
        setupSpeechRecognizer()

        mainHandler.postDelayed(proactiveRunnable, PROACTIVE_IDLE_MS)
        moveToEmptySpotAndSit()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}
        try {
            if (::avatarView.isInitialized) {
                windowManager.removeView(avatarView)
            }
        } catch (_: Exception) {}
    }

    private fun startForegroundSafe() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Chiku AI Companion",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)

            val notification = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Chiku AI Active")
                .setContentText("Sun rahi hoon... kuch bhi bolo!")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build()

            startForeground(101, notification)
        }
    }

    private fun setupOverlayView() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            180,
            180,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 100
            y = 300
        }

        // Agar aapke paas custom 3D/Lottie/ImageView hai to is TextView ki jagah apna view lagao
        avatarView = TextView(this).apply {
            text = "🧚‍♀️"
            textSize = 42f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setOnTouchListener(createDragTouchListener())
        }

        mainHandler.post {
            windowManager.addView(avatarView, layoutParams)
        }
    }

    private fun createDragTouchListener(): View.OnTouchListener {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        return View.OnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true
                    layoutParams.x = initialX + dx
                    layoutParams.y = initialY + dy
                    updateOverlayLayoutSafe()
                    setAvatarState(ChikuState.FLY)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        // Tap karne par turant sunna start karo
                        lastInteractionTime = System.currentTimeMillis()
                        startListeningFast()
                    } else {
                        setAvatarState(ChikuState.SIT)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun updateOverlayLayoutSafe() {
        mainHandler.post {
            try {
                if (::avatarView.isInitialized && avatarView.isAttachedToWindow) {
                    windowManager.updateViewLayout(avatarView, layoutParams)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Layout update skipped: ${e.message}")
            }
        }
    }

    /**
     * Spatial Awareness: Khali jagah dhoondh kar smoothly wahan jaakar baitho
     */
    private fun moveToEmptySpotAndSit() {
        val spot = ChikuAccessibilityService.instance?.findEmptySpot(180, 180) ?: return
        animateMoveTo(spot.first, spot.second) {
            setAvatarState(ChikuState.SIT)
        }
    }

    private fun animateMoveTo(targetX: Int, targetY: Int, onDone: () -> Unit) {
        mainHandler.post {
            setAvatarState(ChikuState.FLY)
            val startX = layoutParams.x
            val startY = layoutParams.y
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 550L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    layoutParams.x = (startX + (targetX - startX) * f).toInt()
                    layoutParams.y = (startY + (targetY - startY) * f).toInt()
                    updateOverlayLayoutSafe()
                }
                start()
            }
            mainHandler.postDelayed({ onDone() }, 560L)
        }
    }

    /**
     * Kinetic State-Machine Animation (Main-thread safe)
     */
    private fun setAvatarState(state: ChikuState) {
        currentState = state
        mainHandler.post {
            avatarView.animate().cancel()
            when (state) {
                ChikuState.FLY -> {
                    avatarView.rotation = 0f
                    avatarView.animate().translationY(-14f).scaleX(1.05f).scaleY(1.05f).setDuration(250).start()
                }
                ChikuState.SIT -> {
                    avatarView.animate().translationY(0f).rotation(0f).scaleX(1f).scaleY(1f).setDuration(250).start()
                }
                ChikuState.WAVE -> {
                    avatarView.animate().rotation(14f).setDuration(140).withEndAction {
                        avatarView.animate().rotation(-14f).setDuration(140).withEndAction {
                            avatarView.animate().rotation(0f).setDuration(140).start()
                        }.start()
                    }.start()
                }
                ChikuState.THINK -> {
                    avatarView.animate().rotation(-8f).scaleX(0.95f).scaleY(0.95f).setDuration(200).start()
                }
                ChikuState.LOOK_AROUND -> {
                    avatarView.animate().rotationY(20f).setDuration(220).withEndAction {
                        avatarView.animate().rotationY(-20f).setDuration(220).withEndAction {
                            avatarView.animate().rotationY(0f).setDuration(180).start()
                        }.start()
                    }.start()
                }
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("hi", "IN")
            tts?.setPitch(1.18f) // Sweet female-like default tone
            tts?.setSpeechRate(1.08f) // Crisp, fast human pace
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    isSpeaking = true
                    setAvatarState(ChikuState.WAVE)
                }

                override fun onDone(utteranceId: String?) {
                    isSpeaking = false
                    lastInteractionTime = System.currentTimeMillis()
                    mainHandler.postDelayed({
                        if (!isSpeaking && !isProcessing) {
                            setAvatarState(ChikuState.SIT)
                            startListeningFast()
                        }
                    }, 180L)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    isSpeaking = false
                    mainHandler.post { startListeningFast() }
                }
            })
            startListeningFast()
        } else {
            Log.e(TAG, "TTS initialization failed")
        }
    }

    private fun applyMoodVoiceAndMotion(mood: ChikuMood) {
        currentMood = mood
        when (mood) {
            ChikuMood.HAPPY -> {
                tts?.setPitch(1.25f)
                tts?.setSpeechRate(1.12f)
                setAvatarState(ChikuState.WAVE)
            }
            ChikuMood.EXCITED -> {
                tts?.setPitch(1.30f)
                tts?.setSpeechRate(1.18f)
                setAvatarState(ChikuState.FLY)
            }
            ChikuMood.FUNNY -> {
                tts?.setPitch(1.22f)
                tts?.setSpeechRate(1.10f)
                setAvatarState(ChikuState.LOOK_AROUND)
            }
            ChikuMood.CARING -> {
                tts?.setPitch(1.12f)
                tts?.setSpeechRate(1.00f)
                setAvatarState(ChikuState.SIT)
            }
            ChikuMood.CURIOUS -> {
                tts?.setPitch(1.20f)
                tts?.setSpeechRate(1.06f)
                setAvatarState(ChikuState.LOOK_AROUND)
            }
            ChikuMood.CALM -> {
                tts?.setPitch(1.16f)
                tts?.setSpeechRate(1.05f)
                setAvatarState(ChikuState.SIT)
            }
        }
    }

    private fun speakChunk(text: String, flushQueue: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val mode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val id = UUID.randomUUID().toString()
        tts?.speak(clean, mode, null, id)
    }

    private fun setupSpeechRecognizer() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                Log.e(TAG, "SpeechRecognizer not available on this device")
                return@post
            }
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        isListening = true
                    }

                    override fun onBeginningOfSpeech() {
                        lastInteractionTime = System.currentTimeMillis()
                        setAvatarState(ChikuState.LOOK_AROUND)
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        isListening = false
                    }

                    override fun onError(error: Int) {
                        isListening = false
                        // Turant re-arm karo taaki kabhi deaf na ho
                        if (!isSpeaking && !isProcessing) {
                            mainHandler.postDelayed({ startListeningFast() }, 250L)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isListening = false
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val spokenText = matches?.firstOrNull()?.trim().orEmpty()
                        if (spokenText.isNotEmpty()) {
                            handleUserSpeech(spokenText)
                        } else {
                            startListeningFast()
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
        }
    }

    private fun startListeningFast() {
        mainHandler.post {
            if (isListening || isSpeaking || isProcessing) return@post
            try {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    // Short silence cutoff (super fast response)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, FAST_SILENCE_MS)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, FAST_SILENCE_MS)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 400L)
                }
                speechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start listening: ${e.message}")
            }
        }
    }

    private fun handleUserSpeech(spokenText: String) {
        lastInteractionTime = System.currentTimeMillis()
        isProcessing = true
        isFirstChunkOfReply = true
        setAvatarState(ChikuState.THINK)

        brain.askStreaming(
            userText = spokenText,
            onChunk = { chunk ->
                speakChunk(chunk, flushQueue = isFirstChunkOfReply)
                isFirstChunkOfReply = false
            },
            onComplete = { reply ->
                isProcessing = false
                applyMoodVoiceAndMotion(reply.mood)
                if (reply.actionTaken) {
                    speakChunk(reply.text, flushQueue = true)
                    // App open hone ke baad khali jagah dhoondh kar wahan shift ho jao
                    mainHandler.postDelayed({ moveToEmptySpotAndSit() }, 1200L)
                }
            }
        )
    }
}
