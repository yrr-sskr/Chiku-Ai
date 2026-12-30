package com.chiku.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

class ChikuOverlayService : Service(), TextToSpeech.OnInitListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var avatarView: ImageView
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var screenCapture: ChikuScreenCapture

    private var tts: TextToSpeech? = null
    @Volatile private var isSpeaking = false
    private var vadJob: Job? = null
    private var roamJob: Job? = null
    private var proactiveJob: Job? = null
    private var lastUserSpeechMs = System.currentTimeMillis()

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        screenCapture = ChikuScreenCapture(this)
        tts = TextToSpeech(this, this)

        startForeground(NOTIFICATION_ID, buildNotification())
        attachBorderlessAvatar()
        startRoamingLoop()
        startAlwaysOnVadLoop()
        startProactiveCheckInLoop()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("hi", "IN")
        }
    }

    private fun attachBorderlessAvatar() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            dpToPx(132),
            dpToPx(132),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 48
            y = 260
        }

        avatarView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            runCatching {
                assets.open("chiku_avatar.png").use { stream ->
                    setImageBitmap(BitmapFactory.decodeStream(stream))
                }
            }.onFailure {
                setImageResource(android.R.mipmap.sym_def_app_icon)
            }

            var downRawX = 0f
            var downRawY = 0f
            var startX = 0
            var startY = 0

            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = layoutParams.x
                        startY = layoutParams.y
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        layoutParams.x = (startX + (event.rawX - downRawX)).toInt()
                        layoutParams.y = (startY + (event.rawY - downRawY)).toInt()
                        windowManager.updateViewLayout(this, layoutParams)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (abs(event.rawX - downRawX) < 12 && abs(event.rawY - downRawY) < 12) {
                            speak("Haan, main yahin hoon.")
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        windowManager.addView(avatarView, layoutParams)
    }

    private fun startRoamingLoop() {
        roamJob = serviceScope.launch(Dispatchers.Main) {
            val metrics = resources.displayMetrics
            val maxX = (metrics.widthPixels - avatarView.width.coerceAtLeast(132)).coerceAtLeast(0)
            val maxY = (metrics.heightPixels - avatarView.height.coerceAtLeast(132)).coerceAtLeast(200)

            while (isActive) {
                delay(Random.nextLong(2500L, 6000L))
                if (isSpeaking) continue
                val targetX = Random.nextInt(0, maxX + 1)
                val targetY = Random.nextInt(120, maxY + 1)
                layoutParams.x = targetX
                layoutParams.y = targetY
                runCatching { windowManager.updateViewLayout(avatarView, layoutParams) }
            }
        }
    }

    private fun startAlwaysOnVadLoop() {
        vadJob = serviceScope.launch(Dispatchers.IO) {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return@launch

            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }.getOrNull() ?: return@launch

            val buffer = ShortArray(1024)
            recorder.startRecording()

            try {
                while (isActive) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0 && !isSpeaking) {
                        val rms = computeRms(buffer, read)
                        if (rms > 1400.0) {
                            lastUserSpeechMs = System.currentTimeMillis()
                            // Yahan streaming STT / Gemini + ElevenLabs PCM hook jodo
                        }
                    }
                    delay(40L)
                }
            } finally {
                runCatching { recorder.stop() }
                recorder.release()
            }
        }
    }

    private fun startProactiveCheckInLoop() {
        proactiveJob = serviceScope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(35_000L)
                val silentFor = System.currentTimeMillis() - lastUserSpeechMs
                if (!isSpeaking && silentFor > 30_000L) {
                    val lines = listOf(
                        "Kya chal raha hai? Screen pe kuch naya dikhe to bataun?",
                        "Chup kyun ho? Kisi ko call karna hai ya kuch check karna hai?"
                    )
                    speak(lines.random())
                }
            }
        }
    }

    fun speak(text: String) {
        isSpeaking = true
        mainHandler.post {
            avatarView.animate().scaleX(1.08f).scaleY(1.08f).setDuration(180).start()
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "chiku_utt")
        }
        serviceScope.launch {
            delay(2600L)
            isSpeaking = false
            mainHandler.post {
                avatarView.animate().scaleX(1.0f).scaleY(1.0f).setDuration(180).start()
            }
        }
    }

    private fun computeRms(samples: ShortArray, count: Int): Double {
        var sum = 0.0
        for (i in 0 until count) {
            val s = samples[i].toDouble()
            sum += s * s
        }
        return sqrt(sum / count)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun buildNotification(): Notification {
        val channelId = "chiku_live_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Chiku AI Live", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Chiku AI")
            .setSmallIcon(android.R.mipmap.sym_def_app_icon)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        vadJob?.cancel()
        roamJob?.cancel()
        proactiveJob?.cancel()
        serviceScope.cancel()
        screenCapture.releaseProjection()
        tts?.shutdown()
        runCatching { windowManager.removeView(avatarView) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = 4041
    }
}
