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
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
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

class ChikuOverlayService : Service(), TextToSpeech.OnInitListener {

    private lateinit var windowManager: WindowManager
    private lateinit var rootContainer: LinearLayout
    private lateinit var bubbleView: TextView
    private lateinit var avatarView: ImageView
    private lateinit var micBtn: TextView
    private lateinit var chatRow: LinearLayout
    private lateinit var chatInput: EditText
    private lateinit var params: WindowManager.LayoutParams

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val animators = mutableListOf<ObjectAnimator>()

    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isChatOpen = false

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        tts = TextToSpeech(this, this)

        buildOverlayUI()
        attachDragAndTapListener()
        startIdleAnimations()

        mainHandler.postDelayed({
            showBubble("Hello Boss! Mujhe tap karo ya Mic dabao!")
        }, 350L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    private fun buildOverlayUI() {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        // 1. Speech Bubble above Chiku
        bubbleView = TextView(this).apply {
            text = "Chiku AI ready!"
            setTextColor(Color.parseColor("#F0F9FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            maxWidth = dp(240)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = createBubbleBackground(Color.parseColor("#38BDF8"))
            elevation = dp(6).toFloat()
        }

        val bubbleLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(4)
        }
        rootContainer.addView(bubbleView, bubbleLp)

        // 2. Floating Peacock Avatar Image
        avatarView = ImageView(this).apply {
            try {
                assets.open("chiku_avatar.png").use { input ->
                    setImageBitmap(BitmapFactory.decodeStream(input))
                }
            } catch (e: Exception) {
                setImageResource(android.R.drawable.sym_def_app_icon)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Chiku AI Avatar"
        }

        val avatarLp = LinearLayout.LayoutParams(dp(138), dp(175))
        rootContainer.addView(avatarView, avatarLp)

        // 3. Compact Floating Control Pill (Mic, Chat, Close)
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

        micBtn = createPillIconButton("🎤", "#0EA5E9") {
            if (isListening) stopListening() else startListening()
        }
        val chatBtn = createPillIconButton("💬", "#334155") {
            if (isChatOpen) closeChatInput() else openChatInput()
        }
        val closeBtn = createPillIconButton("✕", "#7F1D1D") {
            stopSelf()
        }

        controlBar.addView(micBtn, pillIconLayoutParams(rightMargin = dp(6)))
        controlBar.addView(chatBtn, pillIconLayoutParams(rightMargin = dp(6)))
        controlBar.addView(closeBtn, pillIconLayoutParams(rightMargin = 0))

        val barLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(2)
        }
        rootContainer.addView(controlBar, barLp)

        // 4. Hidden Overlay Text Input Row (toggled by Chat Button)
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
        chatRow.addView(sendBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(4) })

        val chatLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(6)
        }
        rootContainer.addView(chatRow, chatLp)

        // Overlay window layout flags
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
            x = (resources.displayMetrics.widthPixels * 0.45f).toInt()
            y = (resources.displayMetrics.heightPixels * 0.30f).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        try {
            windowManager.addView(rootContainer, params)
        } catch (e: Exception) {
            stopSelf()
        }
    }

    private fun createBubbleBackground(strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(Color.parseColor("#E60B1528"))
            setStroke(dp(1), strokeColor)
        }
    }

    private fun createPillIconButton(label: String, bgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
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
    }

    private fun pillIconLayoutParams(rightMargin: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(dp(30), dp(30)).apply {
            this.rightMargin = rightMargin
        }
    }

    private fun attachDragAndTapListener() {
        avatarView.setOnTouchListener(object : View.OnTouchListener {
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
                            val maxX = (resources.displayMetrics.widthPixels - dp(120)).coerceAtLeast(0)
                            val maxY = (resources.displayMetrics.heightPixels - dp(150)).coerceAtLeast(0)
                            params.x = (initialX + dx.toInt()).coerceIn(0, maxX)
                            params.y = (initialY + dy.toInt()).coerceIn(0, maxY)
                            safeUpdateLayout()
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!isDragging) {
                            v.performClick()
                            if (isListening) stopListening() else startListening()
                        }
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun startIdleAnimations() {
        avatarView.pivotX = dp(69).toFloat()
        avatarView.pivotY = dp(165).toFloat()

        val floatAnim = ObjectAnimator.ofFloat(avatarView, "translationY", 0f, -dp(9).toFloat()).apply {
            duration = 2300L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val breatheY = ObjectAnimator.ofFloat(avatarView, "scaleY", 1f, 1.04f).apply {
            duration = 2100L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val breatheX = ObjectAnimator.ofFloat(avatarView, "scaleX", 1f, 1.025f).apply {
            duration = 2100L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        val swayAnim = ObjectAnimator.ofFloat(avatarView, "rotation", -2.2f, 2.2f).apply {
            duration = 3200L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        animators.addAll(listOf(floatAnim, breatheY, breatheX, swayAnim))
    }

    private fun openChatInput() {
        isChatOpen = true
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
    }

    private fun submitTypedMessage() {
        val text = chatInput.text.toString().trim()
        chatInput.setText("")
        closeChatInput()
        if (text.isNotEmpty()) {
            handleUserPrompt(text)
        }
    }

    private fun startListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showBubble("Mic permission allow karo Boss!")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showBubble("Voice engine nahi mila — 💬 Chat button se likh kar poocho!")
            openChatInput()
            return
        }

        stopSpeaking()

        mainHandler.post {
            try {
                speechRecognizer?.destroy()
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            isListening = true
                            setMicVisualState(true)
                            showBubble("Sun rahi hoon... 🎤", Color.parseColor("#F472B6"))
                        }

                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}

                        override fun onEndOfSpeech() {
                            isListening = false
                            setMicVisualState(false)
                        }

                        override fun onError(error: Int) {
                            isListening = false
                            setMicVisualState(false)
                            val msg = when (error) {
                                SpeechRecognizer.ERROR_NO_MATCH -> "Kuch samajh nahi aaya, phir se bolo!"
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Awaaz nahi aayi Boss, mic dabao!"
                                SpeechRecognizer.ERROR_AUDIO -> "Mic busy ya error hai Boss."
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission allow karo Boss!"
                                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                                    "Voice net issue — 💬 Chat button se likho!"
                                else -> "Sunne mein problem aayi, phir try karo!"
                            }
                            showBubble(msg)
                        }

                        override fun onResults(results: Bundle?) {
                            isListening = false
                            setMicVisualState(false)
                            val spoken = results
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                                ?.trim()
                            if (!spoken.isNullOrEmpty()) {
                                handleUserPrompt(spoken)
                            } else {
                                showBubble("Phir se bolo Boss!")
                            }
                        }

                        override fun onPartialResults(partialResults: Bundle?) {
                            val partial = partialResults
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                            if (!partial.isNullOrBlank()) {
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
                }
                speechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                isListening = false
                setMicVisualState(false)
                showBubble("Mic start nahi hua — 💬 se type karo!")
            }
        }
    }

    private fun stopListening() {
        mainHandler.post {
            try {
                speechRecognizer?.stopListening()
            } catch (e: Exception) {
                // Ignore if already stopped
            }
            isListening = false
            setMicVisualState(false)
        }
    }

    private fun setMicVisualState(active: Boolean) {
        micBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(if (active) "#EC4899" else "#0EA5E9"))
        }
    }

    private fun handleUserPrompt(prompt: String) {
        showBubble("Soch rahi hoon... ✨", Color.parseColor("#A78BFA"))
        serviceScope.launch {
            val reply = ChikuBrain.processQuery(this@ChikuOverlayService, prompt)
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
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            val voiceLang = getSharedPreferences(ChikuBrain.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(ChikuBrain.KEY_VOICE_LANG, "en-IN") ?: "en-IN"
            val preferred = if (voiceLang == "hi-IN") Locale("hi", "IN") else Locale("en", "IN")
            val result = engine.setLanguage(preferred)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.language = Locale.getDefault()
            }
            engine.setPitch(1.12f)
            engine.setSpeechRate(1.0f)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        bubbleView.background = createBubbleBackground(Color.parseColor("#22D3EE"))
                    }
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        bubbleView.background = createBubbleBackground(Color.parseColor("#38BDF8"))
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {}
            })
            ttsReady = true
        }
    }

    private fun speakOut(rawText: String) {
        if (!ttsReady) return
        val speechText = rawText.replace(Regex("[^\\p{L}\\p{N}\\p{M}\\s.,!?':;/%-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (speechText.isEmpty()) return

        try {
            tts?.speak(speechText, TextToSpeech.QUEUE_FLUSH, null, "chiku_reply_${System.currentTimeMillis()}")
        } catch (e: Exception) {
            // Safe ignore
        }
    }

    private fun stopSpeaking() {
        try {
            tts?.stop()
        } catch (e: Exception) {
            // Safe ignore
        }
    }

    private fun safeUpdateLayout() {
        try {
            windowManager.updateViewLayout(rootContainer, params)
        } catch (e: Exception) {
            // Safe ignore
        }
    }

    private fun startForegroundNotification() {
        val channelId = "chiku_ai_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Chiku AI Active",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Chiku AI")
            .setContentText("Tap Chiku on screen to speak or chat!")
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
        } catch (e: Exception) {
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
        super.onDestroy()
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        animators.forEach { it.cancel() }
        animators.clear()

        try {
            speechRecognizer?.destroy()
        } catch (e: Exception) {
            // Safe ignore
        }
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
            // Safe ignore
        }
        if (::rootContainer.isInitialized) {
            try {
                windowManager.removeView(rootContainer)
            } catch (e: Exception) {
                // Safe ignore
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
