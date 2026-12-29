package com.chiku.ai

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.MediaStore
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ChikuBrain processes voice and typed commands in Hindi, Hinglish, and English.
 * Priority pipeline:
 * 1) Instant offline phone actions (Apps, Torch, Volume, Time, Date, Battery, Call, Search, Navigation)
 * 2) Safe offline basic math calculator
 * 3) Optional Gemini API (gemini-3.5-flash-lite) when user provides a free AI Studio API key
 * 4) Smart offline Hinglish conversational brain (greetings, jokes, motivation, identity)
 * 5) Zero-key online knowledge lookup (DuckDuckGo Instant Answer + Wikipedia REST API)
 */
object ChikuBrain {

    const val PREFS_NAME = "chiku_prefs"
    const val KEY_GEMINI_API = "gemini_api_key"
    const val KEY_VOICE_LANG = "voice_language"

    private const val GEMINI_MODEL = "gemini-3.5-flash-lite"
    private const val MAX_HISTORY_PAIRS = 4
    private const val USER_AGENT = "ChikuAI/1.0 (Android Assistant)"

    private val historyLock = Any()
    private val conversationHistory = mutableListOf<Pair<String, String>>() // (role, text)

    /** Clears in-memory multi-turn conversation context. */
    fun clearHistory() {
        synchronized(historyLock) {
            conversationHistory.clear()
        }
    }

    /** Main entry point called off the UI thread to compute Chiku's reply. */
    suspend fun processQuery(context: Context, rawInput: String): String = withContext(Dispatchers.IO) {
        val original = rawInput.trim()
        if (original.isEmpty()) {
            return@withContext "Kuch bolo ya type karo Boss, main sun rahi hoon!"
        }

        // Remove common wake word prefixes so commands parse cleanly
        val cleaned = stripWakeWord(original)
        if (cleaned.isEmpty()) {
            return@withContext "Haan Boss, bolo! Kya help karu?"
        }

        val lower = cleaned.lowercase(Locale.getDefault())

        // 1. Instant offline device commands (always fastest)
        handleDeviceCommand(context, cleaned, lower)?.let { return@withContext it }

        // 2. Quick offline math calculation
        handleMathCommand(lower)?.let { return@withContext it }

        // 3. Optional full AI via user-provided Gemini API key
        val apiKey = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_API, "")
            ?.trim()
            .orEmpty()

        if (apiKey.isNotEmpty()) {
            val geminiResult = askGemini(apiKey, cleaned)
            if (geminiResult.text != null) {
                return@withContext geminiResult.text
            }
            if (geminiResult.authError) {
                val offline = handleOfflineChat(lower)
                return@withContext offline ?: "Boss, Gemini API Key invalid ya quota khatam lag raha hai. Settings mein key check kar lo!"
            }
        }

        // 4. Smart offline conversational replies
        handleOfflineChat(lower)?.let { return@withContext it }

        // 5. Free no-key online knowledge (DuckDuckGo + Wikipedia)
        askDuckDuckGo(cleaned)?.let { return@withContext it }
        askWikipedia(cleaned, looksHindi(original))?.let { return@withContext it }

        // 6. Helpful fallback so Chiku never stays silent
        return@withContext "Boss, abhi mujhe iska exact jawab nahi mila! Internet ON rakho ya app mein free Gemini API Key save kar do—phir main sab kuch smartly bataungi."
    }

    /** Strips wake words like "Hey Chiku" from the beginning of a sentence. */
    private fun stripWakeWord(text: String): String {
        val wakeRegex = Regex(
            pattern = "^(hey|ok|okay|hi|hello|sun|suno|are|oye)?\\s*chiku[,!.\\s]*",
            option = RegexOption.IGNORE_CASE
        )
        return text.replace(wakeRegex, "").trim()
    }

    /** Detects whether the query uses Hindi/Devanagari script. */
    private fun looksHindi(text: String): Boolean {
        return text.any { it in '\u0900'..'\u097F' }
    }

    /** Executes phone control commands (flashlight, volume, navigation, time, battery, search, app launch). */
    private fun handleDeviceCommand(context: Context, raw: String, lower: String): String? {
        // Flashlight / Torch ON & OFF
        val mentionsLight = lower.contains("flashlight") || lower.contains("torch") ||
            lower.contains("flash light") || lower.contains("batti") || lower.contains("light")
        if (mentionsLight) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("jala") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("bujha") || lower.contains("stop")
            if (turnOn && !turnOff) {
                return toggleFlashlight(context, true)
            } else if (turnOff) {
                return toggleFlashlight(context, false)
            }
        }

        // Volume controls
        if (lower.contains("volume") || lower.contains("awaz") || lower.contains("aawaz") || lower.contains("sound")) {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            return try {
                when {
                    lower.contains("up") || lower.contains("badha") || lower.contains("tez") || lower.contains("high") -> {
                        audio.adjustVolume(AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                        "Volume badha diya Boss!"
                    }
                    lower.contains("down") || lower.contains("kam") || lower.contains("low") || lower.contains("dhim") -> {
                        audio.adjustVolume(AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                        "Volume kam kar diya Boss!"
                    }
                    lower.contains("mute") || lower.contains("silent") || lower.contains("band") -> {
                        audio.adjustVolume(AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                        "Awaz mute kar di Boss!"
                    }
                    else -> null
                }
            } catch (e: Exception) {
                "Volume change karne mein permission issue aaya Boss."
            }
        }

        // Accessibility navigation shortcuts
        if (lower == "go home" || lower == "home" || lower == "home screen" || lower.contains("home jao")) {
            val ok = ChikuAccessibilityService.instance?.performHome() ?: false
            return if (ok) "Home screen par aa gaye Boss!" else "Iske liye app se Chiku Accessibility ON kar do Boss."
        }
        if (lower == "go back" || lower == "back" || lower == "wapas" || lower.contains("piche jao") || lower.contains("back jao")) {
            val ok = ChikuAccessibilityService.instance?.performBack() ?: false
            return if (ok) "Back kar diya!" else "Iske liye app se Chiku Accessibility ON kar do Boss."
        }
        if (lower.contains("recent app") || lower == "recents" || lower.contains("background app")) {
            val ok = ChikuAccessibilityService.instance?.performRecents() ?: false
            return if (ok) "Recent apps khol diye!" else "Iske liye app se Chiku Accessibility ON kar do Boss."
        }
        if (lower.contains("open notification") || lower.contains("notification kholo") || lower.contains("notifications dikhao")) {
            val ok = ChikuAccessibilityService.instance?.performNotifications() ?: false
            return if (ok) "Notifications panel khol diya!" else "Iske liye app se Chiku Accessibility ON kar do Boss."
        }
        if (lower.contains("scroll down") || lower.contains("niche scroll") || lower.contains("neeche scroll")) {
            val ok = ChikuAccessibilityService.instance?.scrollScreen(true) ?: false
            return if (ok) "Neeche scroll kar diya!" else "Scroll ke liye Chiku Accessibility ON kar do Boss."
        }
        if (lower.contains("scroll up") || lower.contains("upar scroll")) {
            val ok = ChikuAccessibilityService.instance?.scrollScreen(false) ?: false
            return if (ok) "Upar scroll kar diya!" else "Scroll ke liye Chiku Accessibility ON kar do Boss."
        }

        // Time & Date
        if (lower.contains("time") || lower.contains("samay") || lower.contains("kitne baje") || lower.contains("baja hai")) {
            val time = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return "Abhi $time ho rahe hain Boss!"
        }
        if (lower.contains("date") || lower.contains("tarikh") || lower.contains("taareekh") || lower.contains("aaj kya din")) {
            val date = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date())
            return "Aaj $date hai Boss!"
        }

        // Battery Percentage & Charging State
        if (lower.contains("battery") || lower.contains("charging") || lower.contains("charge kitna")) {
            return getBatteryInfo(context)
        }

        // Dial Phone Number (uses ACTION_DIAL so no extra CALL_PHONE permission is needed)
        val dialRegex = Regex("(?:call|dial|phone lagao|call karo)\\s+([+]?[0-9][0-9\\s-]{4,})")
        dialRegex.find(lower)?.let { match ->
            val digits = match.groupValues[1].replace(Regex("[^+0-9]"), "")
            return try {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                "$digits dial kar rahi hoon Boss!"
            } catch (e: Exception) {
                "Dialer open karne mein problem aayi Boss."
            }
        }

        // YouTube search / play song
        val ytSearch = extractYouTubeQuery(raw)
        if (!ytSearch.isNullOrBlank()) {
            return try {
                val encoded = URLEncoder.encode(ytSearch, "UTF-8")
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=$encoded")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(intent)
                "YouTube par '$ytSearch' search kar diya Boss!"
            } catch (e: Exception) {
                "YouTube kholne mein error aaya Boss."
            }
        }

        // Google web search
        val googleQuery = extractGoogleQuery(raw)
        if (!googleQuery.isNullOrBlank()) {
            return try {
                val encoded = URLEncoder.encode(googleQuery, "UTF-8")
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/search?q=$encoded")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(intent)
                "Google par '$googleQuery' khol diya Boss!"
            } catch (e: Exception) {
                "Browser kholne mein problem aayi Boss."
            }
        }

        // Open any installed app
        val appTarget = extractAppName(lower)
        if (appTarget != null) {
            return openAppByName(context, appTarget)
        }

        return null
    }

    /** Turns the device rear flashlight ON or OFF safely using CameraManager. */
    private fun toggleFlashlight(context: Context, enable: Boolean): String {
        return try {
            val camManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var flashCamId: String? = null
            for (id in camManager.cameraIdList) {
                val chars = camManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (hasFlash) {
                    flashCamId = id
                    break
                }
            }
            if (flashCamId != null) {
                camManager.setTorchMode(flashCamId, enable)
                if (enable) "Flashlight ON kar di Boss!" else "Flashlight OFF kar di Boss!"
            } else {
                "Is phone mein flashlight nahi mili Boss."
            }
        } catch (e: Exception) {
            "Flashlight control nahi ho paya Boss."
        }
    }

    /** Reads current battery percentage and charging status from sticky broadcast. */
    private fun getBatteryInfo(context: Context): String {
        return try {
            val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL

            if (level >= 0 && scale > 0) {
                val pct = (level * 100f / scale).toInt()
                if (isCharging) "Battery $pct% hai aur phone charge ho raha hai Boss!"
                else "Battery abhi $pct% hai Boss!"
            } else {
                "Battery level read nahi ho paya."
            }
        } catch (e: Exception) {
            "Battery check karne mein error aaya."
        }
    }

    /** Extracts search text for YouTube commands like "youtube par arijit singh chalao". */
    private fun extractYouTubeQuery(raw: String): String? {
        val patterns = listOf(
            Regex("(?i)youtube\\s+(?:par|pe|mein|me|on)\\s+(.+?)(?:\\s+(?:chalao|lagao|play karo|search karo|dhundo|dikhao))?$"),
            Regex("(?i)(?:play|search)\\s+(.+?)\\s+on\\s+youtube$"),
            Regex("(?i)youtube\\s+search\\s+(.+)$")
        )
        for (p in patterns) {
            p.find(raw.trim())?.let { match ->
                val result = match.groupValues[1].trim()
                if (result.isNotEmpty()) return result
            }
        }
        return null
    }

    /** Extracts search text for Google commands like "google par weather search karo". */
    private fun extractGoogleQuery(raw: String): String? {
        val patterns = listOf(
            Regex("(?i)google\\s+(?:par|pe|mein|me)\\s+(.+?)(?:\\s+(?:search karo|dhundo|dikhao|kholo))?$"),
            Regex("(?i)search\\s+(.+?)\\s+on\\s+google$"),
            Regex("(?i)google\\s+search\\s+(.+)$")
        )
        for (p in patterns) {
            p.find(raw.trim())?.let { match ->
                val result = match.groupValues[1].trim()
                if (result.isNotEmpty()) return result
            }
        }
        return null
    }

    /** Extracts app name from "open youtube", "whatsapp kholo", "camera chalu karo", etc. */
    private fun extractAppName(lower: String): String? {
        val patterns = listOf(
            Regex("^(?:open|launch|start)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:kholo|khol do|open karo|chalu karo|start karo|chalao)$")
        )
        for (p in patterns) {
            p.find(lower)?.let { match ->
                val candidate = match.groupValues[1].replace(" app", "").trim()
                if (candidate.isNotEmpty() && candidate != "light" && candidate != "torch" && candidate != "flashlight") {
                    return candidate
                }
            }
        }
        return null
    }

    /** Attempts to launch a system action, known app package, or dynamically matched launcher app. */
    private fun openAppByName(context: Context, name: String): String {
        val pm = context.packageManager

        when {
            name.contains("setting") -> return launchIntentSafe(
                context,
                Intent(Settings.ACTION_SETTINGS),
                "Settings khol di Boss!"
            )
            name.contains("camera") -> return launchIntentSafe(
                context,
                Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                "Camera khol diya Boss!"
            )
            name.contains("wifi") || name.contains("wi-fi") -> return launchIntentSafe(
                context,
                Intent(Settings.ACTION_WIFI_SETTINGS),
                "Wi-Fi settings khol di Boss!"
            )
            name.contains("bluetooth") -> return launchIntentSafe(
                context,
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "Bluetooth settings khol di Boss!"
            )
        }

        val aliases = mapOf(
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube",
            "instagram" to "com.instagram.android",
            "insta" to "com.instagram.android",
            "chrome" to "com.android.chrome",
            "browser" to "com.android.chrome",
            "telegram" to "org.telegram.messenger",
            "spotify" to "com.spotify.music",
            "facebook" to "com.facebook.katana",
            "snapchat" to "com.snapchat.android",
            "play store" to "com.android.vending",
            "playstore" to "com.android.vending",
            "maps" to "com.google.android.apps.maps",
            "google maps" to "com.google.android.apps.maps",
            "gmail" to "com.google.android.gm",
            "photos" to "com.google.android.apps.photos",
            "gallery" to "com.google.android.apps.photos",
            "calculator" to "com.google.android.calculator"
        )

        aliases[name]?.let { pkg ->
            pm.getLaunchIntentForPackage(pkg)?.let { intent ->
                return launchIntentSafe(context, intent, "${name.replaceFirstChar { it.uppercase() }} khol diya Boss!")
            }
        }

        // Dynamic scan of all launcher apps installed on the user's phone
        return try {
            val mainIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = pm.queryIntentActivities(mainIntent, 0)
            val matched = apps.firstOrNull { resolveInfo ->
                val label = resolveInfo.loadLabel(pm).toString().lowercase(Locale.getDefault())
                label == name || label.contains(name)
            }
            if (matched != null) {
                val pkg = matched.activityInfo.packageName
                val label = matched.loadLabel(pm).toString()
                val launch = pm.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launchIntentSafe(context, launch, "$label khol diya Boss!")
                } else {
                    "$label start nahi ho paya Boss."
                }
            } else {
                "'$name' app phone mein nahi mila Boss!"
            }
        } catch (e: Exception) {
            "App kholne mein error aaya Boss."
        }
    }

    private fun launchIntentSafe(context: Context, intent: Intent, successMsg: String): String {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            successMsg
        } catch (e: Exception) {
            "Yeh app open nahi ho paya Boss."
        }
    }

    /** Safely evaluates simple two-number math expressions in Hindi/Hinglish/English. */
    private fun handleMathCommand(lower: String): String? {
        val normalized = lower
            .replace("plus", "+")
            .replace("jod", "+")
            .replace("minus", "-")
            .replace("ghata", "-")
            .replace("multiply by", "*")
            .replace("times", "*")
            .replace("guna", "*")
            .replace("into", "*")
            .replace("divide by", "/")
            .replace("divided by", "/")
            .replace("bhaag", "/")
            // Only replace 'x' with '*' when it sits between digits (e.g., 5x4 or 5 x 4)
            .replace(Regex("(?<=\\d)\\s*x\\s*(?=\\d)"), "*")

        val mathRegex = Regex("(-?\\d+(?:\\.\\d+)?)\\s*([+\\-*/])\\s*(-?\\d+(?:\\.\\d+)?)")
        val match = mathRegex.find(normalized) ?: return null
        val a = match.groupValues[1].toDoubleOrNull() ?: return null
        val op = match.groupValues[2]
        val b = match.groupValues[3].toDoubleOrNull() ?: return null

        val result = when (op) {
            "+" -> a + b
            "-" -> a - b
            "*" -> a * b
            "/" -> {
                if (b == 0.0) return "Zero se divide nahi kar sakte Boss!"
                a / b
            }
            else -> return null
        }

        val formatted = if (result % 1.0 == 0.0) result.toLong().toString()
        else String.format(Locale.US, "%.2f", result)
        return "Iska jawab $formatted hai Boss!"
    }

    /** Built-in friendly offline responses in Hinglish so Chiku always feels alive. */
    private fun handleOfflineChat(lower: String): String? {
        val jokes = listOf(
            "Ek baar phone ne charger se kaha: Tum mere bina kuch nahi! Charger bola: Tu toh mere bina mar hi jayega!",
            "Teacher: Tumhara homework kahan hai? Pappu: Ma'am, network problem thi isliye dimaag mein download nahi hua!",
            "Doctor: Aapki tabiyat kaise hai? Patient: Wi-Fi jaisi—paas aao toh full, door jao toh no signal!"
        )
        val quotes = listOf(
            "Har bada kaam ek chhote step se shuru hota hai—aaj rukna mat Boss!",
            "Tumhari mehnat ek din sabko jawab degi, bas consistency rakho!",
            "Sapne wo nahi jo neend mein aayein, sapne wo hain jo tumhe sone na dein!"
        )

        return when {
            Regex("^(hi|hello|hey|namaste|hlo|yo|good morning|good afternoon|good evening|good night)\\b").containsMatchIn(lower) -> {
                when {
                    lower.contains("morning") -> "Good Morning Boss! Aaj kya plan hai?"
                    lower.contains("afternoon") -> "Good Afternoon Boss! Kaise chal raha hai din?"
                    lower.contains("evening") -> "Good Evening Boss! Chiku ready hai."
                    lower.contains("night") -> "Good Night Boss! Sweet dreams, kal milte hain!"
                    else -> "Hello Boss! Main Chiku hoon—bolo kya help karu?"
                }
            }
            lower.contains("kaise ho") || lower.contains("kaisi ho") || lower.contains("kya haal") || lower.contains("how are you") ->
                "Main ekdum mast hoon Boss! Tum batao, kaise ho?"
            lower.contains("kya kar rahi") || lower.contains("what are you doing") ->
                "Tumhari screen par wait kar rahi hoon Boss! Koi kaam ho toh bolo."
            lower.contains("tumhara naam") || lower.contains("your name") || lower.contains("who are you") || lower.contains("tum kaun ho") ->
                "Mera naam Chiku AI hai—tumhari personal floating AI assistant!"
            lower.contains("kisne banaya") || lower.contains("who made you") ->
                "Mujhe mere Boss ne apne Android phone ke liye specially banaya hai!"
            lower.contains("joke") || lower.contains("chutkula") || lower.contains("hasa") ->
                jokes.random()
            lower.contains("motivat") || lower.contains("quote") || lower.contains("suvichar") ->
                quotes.random()
            lower.contains("thank") || lower.contains("shukriya") || lower.contains("dhanyawad") ->
                "Welcome Boss! Hamesha ready hoon."
            lower.contains("love you") || lower.contains("pyaar") ->
                "Aww, main bhi hamesha tumhare saath hoon Boss!"
            lower.contains("bye") || lower.contains("alvida") ->
                "Bye Boss! Jab zaroorat ho bas mujhe tap kar dena."
            lower.contains("help") || lower.contains("kya kar sakti") || lower.contains("commands") ->
                "Main apps khol sakti hoon, YouTube/Google search, Torch ON/OFF, Volume, Time, Battery, Math, Jokes, aur Online AI answers de sakti hoon!"
            else -> null
        }
    }

    private data class GeminiResult(val text: String?, val authError: Boolean = false)

    /** Calls Google's Gemini REST API (gemini-3.5-flash-lite) using the user's own API key. */
    private fun askGemini(apiKey: String, prompt: String): GeminiResult {
        var conn: HttpURLConnection? = null
        return try {
            val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent?key=$encodedKey"
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            val contentsArray = JSONArray()
            synchronized(historyLock) {
                for ((role, text) in conversationHistory) {
                    contentsArray.put(JSONObject().apply {
                        put("role", role)
                        put("parts", JSONArray().put(JSONObject().put("text", text)))
                    })
                }
            }
            contentsArray.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            })

            val body = JSONObject().apply {
                put("system_instruction", JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put(
                        "text",
                        "You are Chiku, a cute, loyal, smart Android floating AI assistant. " +
                            "Always reply briefly (1 to 3 short sentences) in the user's language (natural Hinglish if user writes Hinglish/Hindi). " +
                            "Avoid markdown formatting like asterisks, bullets, or hashtags because replies are read aloud by TTS."
                    ))
                ))
                put("contents", contentsArray)
                put("generationConfig", JSONObject().put("maxOutputTokens", 512))
            }

            OutputStreamWriter(conn.outputStream, "UTF-8").use { writer ->
                writer.write(body.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.let { s ->
                BufferedReader(InputStreamReader(s, "UTF-8")).use { it.readText() }
            }.orEmpty()

            if (code == 400 || code == 401 || code == 403) {
                return GeminiResult(null, authError = true)
            }
            if (code !in 200..299 || responseText.isEmpty()) {
                return GeminiResult(null)
            }

            val json = JSONObject(responseText)
            val candidates = json.optJSONArray("candidates") ?: return GeminiResult(null)
            if (candidates.length() == 0) return GeminiResult(null)
            val parts = candidates.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return GeminiResult(null)

            var answer: String? = null
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val txt = part.optString("text", "").trim()
                if (txt.isNotEmpty()) {
                    answer = cleanMarkdown(txt)
                    break
                }
            }

            if (answer != null) {
                synchronized(historyLock) {
                    conversationHistory.add("user" to prompt)
                    conversationHistory.add("model" to answer)
                    while (conversationHistory.size > MAX_HISTORY_PAIRS * 2) {
                        conversationHistory.removeAt(0)
                    }
                }
            }

            GeminiResult(answer)
        } catch (e: Exception) {
            GeminiResult(null)
        } finally {
            conn?.disconnect()
        }
    }

    /** Queries DuckDuckGo's free Instant Answer API (no API key required). */
    private fun askDuckDuckGo(rawQuery: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val cleanQuery = stripQuestionFillers(rawQuery)
            val encoded = URLEncoder.encode(cleanQuery, "UTF-8")
            val url = URL("https://api.duckduckgo.com/?q=$encoded&format=json&no_html=1&skip_disambig=1")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode !in 200..299) return null
            val text = BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { it.readText() }
            val json = JSONObject(text)

            val directAnswer = json.optString("Answer", "").trim()
            if (directAnswer.isNotEmpty()) return shortenForBubble(cleanMarkdown(directAnswer))

            val abstract = json.optString("AbstractText", "").trim()
            if (abstract.isNotEmpty()) return shortenForBubble(cleanMarkdown(abstract))

            null
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Queries Wikipedia Opensearch + REST Summary API (free, no API key required). */
    private fun askWikipedia(rawQuery: String, useHindi: Boolean): String? {
        val searchTopic = stripQuestionFillers(rawQuery)
        if (searchTopic.length < 2) return null

        var summaryLang = if (useHindi) "hi" else "en"
        var title = findWikipediaTitle(searchTopic, summaryLang)
        if (title == null && useHindi) {
            summaryLang = "en"
            title = findWikipediaTitle(searchTopic, summaryLang)
        }
        if (title == null) return null

        var conn: HttpURLConnection? = null
        return try {
            val encodedTitle = URLEncoder.encode(title.replace(" ", "_"), "UTF-8")
            val url = URL("https://$summaryLang.wikipedia.org/api/rest_v1/page/summary/$encodedTitle")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode !in 200..299) return null
            val text = BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { it.readText() }
            val json = JSONObject(text)
            val extract = json.optString("extract", "").trim()
            if (extract.isNotEmpty()) shortenForBubble(extract) else null
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun findWikipediaTitle(topic: String, lang: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val encoded = URLEncoder.encode(topic, "UTF-8")
            val url = URL("https://$lang.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=1&namespace=0&format=json")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode !in 200..299) return null
            val text = BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { it.readText() }
            val arr = JSONArray(text)
            val titles = arr.optJSONArray(1) ?: return null
            if (titles.length() > 0) titles.optString(0).takeIf { it.isNotBlank() } else null
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Removes common English/Hinglish question phrasing so search engines find exact subjects. */
    private fun stripQuestionFillers(raw: String): String {
        return raw.replace(
            Regex(
                "(?i)\\b(what is|who is|tell me about|explain|define|kya hai|kaun hai|kaun tha|kya hota hai|ke bare mein batao|batao|bataiye|please)\\b"
            ),
            " "
        ).replace(Regex("[?.,!]+"), " ").replace(Regex("\\s+"), " ").trim()
    }

    private fun cleanMarkdown(text: String): String {
        return text
            .replace(Regex("\\*+"), "")
            .replace(Regex("`+"), "")
            .replace(Regex("#+\\s*"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Keeps answers concise (max 2 sentences / ~220 chars) for floating bubble & TTS readability. */
    private fun shortenForBubble(text: String): String {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        val sentences = clean.split(Regex("(?<=[.!?।])\\s+"))
        val combined = sentences.take(2).joinToString(" ")
        return if (combined.length > 230) combined.take(227).trimEnd() + "..." else combined
    }
}
