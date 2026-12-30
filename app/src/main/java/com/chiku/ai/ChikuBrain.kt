package com.chiku.ai

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

enum class ChikuMood {
    HAPPY,
    FUNNY,
    CARING,
    CURIOUS,
    EXCITED,
    CALM
}

data class BrainReply(
    val text: String,
    val mood: ChikuMood,
    val actionTaken: Boolean = false
)

class ChikuBrain(private val context: Context, private val apiKey: String) {

    companion object {
        private const val TAG = "ChikuBrain"
        const val PREFS_NAME = "chiku_memory_prefs"
        const val KEY_HISTORY = "recent_history"
        const val KEY_ROAMING_ENABLED = "roaming_enabled"
        const val KEY_GEMINI_API = "gemini_api_key"
        const val KEY_VOICE_LANG = "voice_lang"
        private const val MAX_HISTORY_TURNS = 6
        private const val FAST_MODEL = "gemini-2.0-flash"

        fun wrapPcmAsWav(pcmData: ByteArray, sampleRate: Int): ByteArray {
            val channels = 1
            val bitsPerSample = 16
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val totalDataLen = pcmData.size + 36
            val header = ByteArray(44)

            header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
            header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
            header[4] = (totalDataLen and 0xff).toByte()
            header[5] = ((totalDataLen shr 8) and 0xff).toByte()
            header[6] = ((totalDataLen shr 16) and 0xff).toByte()
            header[7] = ((totalDataLen shr 24) and 0xff).toByte()
            header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
            header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
            header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
            header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
            header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0
            header[20] = 1; header[21] = 0
            header[22] = channels.toByte(); header[23] = 0
            header[24] = (sampleRate and 0xff).toByte()
            header[25] = ((sampleRate shr 8) and 0xff).toByte()
            header[26] = ((sampleRate shr 16) and 0xff).toByte()
            header[27] = ((sampleRate shr 24) and 0xff).toByte()
            header[28] = (byteRate and 0xff).toByte()
            header[29] = ((byteRate shr 8) and 0xff).toByte()
            header[30] = ((byteRate shr 16) and 0xff).toByte()
            header[31] = ((byteRate shr 24) and 0xff).toByte()
            header[32] = (channels * bitsPerSample / 8).toByte(); header[33] = 0
            header[34] = bitsPerSample.toByte(); header[35] = 0
            header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
            header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
            header[40] = (pcmData.size and 0xff).toByte()
            header[41] = ((pcmData.size shr 8) and 0xff).toByte()
            header[42] = ((pcmData.size shr 16) and 0xff).toByte()
            header[43] = ((pcmData.size shr 24) and 0xff).toByte()

            return header + pcmData
        }

        fun transcribeAudio(context: Context, wavBytes: ByteArray): String? {
            val apiKey = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_GEMINI_API, "")?.trim().orEmpty()
            if (apiKey.isEmpty()) return null
            return try {
                val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$FAST_MODEL:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 10000
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }
                val body = JSONObject().put(
                    "contents", JSONArray().put(
                        JSONObject().put(
                            "parts", JSONArray()
                                .put(JSONObject().put("text", "Transcribe this audio accurately in Hinglish or Hindi/English. Output ONLY the spoken text."))
                                .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/wav").put("data", base64Audio)))
                        )
                    )
                )
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                val response = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                JSONObject(response).optJSONArray("candidates")?.getJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")?.getJSONObject(0)
                    ?.optString("text")?.trim()?.takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                Log.e(TAG, "transcribeAudio error: ${e.message}")
                null
            }
        }

        fun processQuery(context: Context, prompt: String): String {
            val apiKey = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_GEMINI_API, "")?.trim().orEmpty()
            if (apiKey.isEmpty()) return "Boss, pehle Settings mein Gemini API key daal do."
            return try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$FAST_MODEL:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 10000
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }
                val body = JSONObject().apply {
                    put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Tum Chiku AI ho — fast, smart, sweet aur natural Hinglish mein 1-2 short sentences mein jawab do."))))
                    put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                }
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                val response = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                JSONObject(response).optJSONArray("candidates")?.getJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")?.getJSONObject(0)
                    ?.optString("text")?.trim().orEmpty().ifEmpty { "Haan Boss, sun rahi hoon!" }
            } catch (e: Exception) {
                Log.e(TAG, "processQuery error: ${e.message}")
                "Thoda network slow hai, ek baar phir bolo."
            }
        }
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val installedAppsCache = mutableMapOf<String, String>()

    init {
        refreshAppIndex()
    }

    fun refreshAppIndex() {
        executor.execute {
            try {
                val pm: PackageManager = context.packageManager
                val intent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolveInfos = pm.queryIntentActivities(intent, 0)
                val tempMap = mutableMapOf<String, String>()
                for (info in resolveInfos) {
                    val label = info.loadLabel(pm)?.toString()?.trim()?.lowercase() ?: continue
                    val pkg = info.activityInfo.packageName
                    if (label.isNotEmpty() && pkg.isNotEmpty()) {
                        tempMap[label] = pkg
                    }
                }
                synchronized(installedAppsCache) {
                    installedAppsCache.clear()
                    installedAppsCache.putAll(tempMap)
                }
                Log.d(TAG, "Indexed ${tempMap.size} installed apps.")
            } catch (e: Exception) {
                Log.e(TAG, "Error indexing apps: ${e.message}")
            }
        }
    }

    private fun tryFastLocalAction(userText: String, onDone: (BrainReply) -> Unit): Boolean {
        val lower = userText.trim().lowercase()

        if (lower.contains("right scroll") || lower.contains("aage scroll") || lower.contains("next page")) {
            ChikuAccessibilityService.instance?.swipeHorizontal(swipeToRightPage = true)
            onDone(BrainReply("Le bhai, right swipe kar diya!", ChikuMood.HAPPY, true))
            return true
        }
        if (lower.contains("left scroll") || lower.contains("peeche scroll") || lower.contains("previous page")) {
            ChikuAccessibilityService.instance?.swipeHorizontal(swipeToRightPage = false)
            onDone(BrainReply("Ye lo, left swipe kar diya!", ChikuMood.HAPPY, true))
            return true
        }

        val openKeywords = listOf("kholo", "khol do", "open ", "chalao", "chalu karo", "launch ")
        val isOpenCommand = openKeywords.any { lower.contains(it) }
        if (isOpenCommand) {
            val cleanedQuery = lower
                .replace("kholo", "")
                .replace("khol do", "")
                .replace("open", "")
                .replace("chalao", "")
                .replace("chalu karo", "")
                .replace("launch", "")
                .replace("app", "")
                .trim()

            if (cleanedQuery.isNotEmpty()) {
                val pkg = findBestPackageMatch(cleanedQuery)
                if (pkg != null) {
                    val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launchIntent)
                        onDone(BrainReply("Khol diya $cleanedQuery!", ChikuMood.EXCITED, true))
                        return true
                    }
                }

                val service = ChikuAccessibilityService.instance
                if (service != null) {
                    onDone(BrainReply("Ek second, screen par $cleanedQuery dhoondh rahi hoon...", ChikuMood.CURIOUS, true))
                    service.findAndClickAppSmart(cleanedQuery) { found ->
                        if (!found) {
                            Log.d(TAG, "Smart search could not find $cleanedQuery on screen")
                        }
                    }
                    return true
                }
            }
        }
        return false
    }

    private fun findBestPackageMatch(query: String): String? {
        synchronized(installedAppsCache) {
            installedAppsCache[query]?.let { return it }
            for ((label, pkg) in installedAppsCache) {
                if (label.contains(query) || query.contains(label)) {
                    return pkg
                }
            }
        }
        return null
    }

    fun askStreaming(
        userText: String,
        onChunk: (String) -> Unit,
        onComplete: (BrainReply) -> Unit
    ) {
        if (tryFastLocalAction(userText, onComplete)) {
            return
        }

        executor.execute {
            val fullReply = StringBuilder()
            val pendingChunk = StringBuilder()

            try {
                val urlStr =
                    "https://generativelanguage.googleapis.com/v1beta/models/$FAST_MODEL:streamGenerateContent?alt=sse&key=$apiKey"
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 15000
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }

                val payload = buildGeminiPayload(userText)
                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }

                BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line?.trim() ?: continue
                        if (!trimmed.startsWith("data:")) continue
                        val jsonPart = trimmed.removePrefix("data:").trim()
                        if (jsonPart.isEmpty() || jsonPart == "[DONE]") continue

                        val chunkText = extractTextFromStreamJson(jsonPart)
                        if (chunkText.isNotEmpty()) {
                            fullReply.append(chunkText)
                            pendingChunk.append(chunkText)

                            if (pendingChunk.any { it == '.' || it == '?' || it == '!' || it == ',' || it == '।' } ||
                                pendingChunk.length >= 28
                            ) {
                                val emit = pendingChunk.toString().trim()
                                pendingChunk.clear()
                                if (emit.isNotEmpty()) {
                                    val cleanEmit = stripMoodTag(emit)
                                    if (cleanEmit.isNotEmpty()) {
                                        mainHandler.post { onChunk(cleanEmit) }
                                    }
                                }
                            }
                        }
                    }
                }

                if (pendingChunk.isNotEmpty()) {
                    val cleanEmit = stripMoodTag(pendingChunk.toString().trim())
                    if (cleanEmit.isNotEmpty()) {
                        mainHandler.post { onChunk(cleanEmit) }
                    }
                }

                val rawText = fullReply.toString().trim()
                val detectedMood = detectMood(rawText)
                val cleanText = stripMoodTag(rawText).ifEmpty { "Haan bhai, sun rahi hoon!" }

                saveHistoryTurn(userText, cleanText)
                mainHandler.post {
                    onComplete(BrainReply(cleanText, detectedMood, false))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Streaming failed: ${e.message}")
                val fallback = "Thoda network slow laga, ek baar phir bol na."
                mainHandler.post {
                    onChunk(fallback)
                    onComplete(BrainReply(fallback, ChikuMood.CARING, false))
                }
            }
        }
    }

    fun getProactiveLine(): BrainReply {
        val lines = listOf(
            "Oye, bilkul shant ho gaye? Sab theek hai na?",
            "Kya hua, koi help chahiye kya?",
            "Bore ho rahi hoon main, kuch baat karo na!",
            "Koi app kholna ho ya kuch kaam ho to batao."
        )
        return BrainReply(lines.random(), ChikuMood.CURIOUS, false)
    }

    private fun buildGeminiPayload(userText: String): JSONObject {
        val systemPrompt = """
            Tum Chiku AI ho — ek pyaari, samajhdaar, natural insaan jaisi companion.
            Hamesha chhote, fast aur natural Hinglish mein jawab do (1-2 short sentences max).
            Robotic mat lagna, dost ki tarah baat karo.
            Har jawab ki shuruat mein ek mood tag zaroor lagao inmein se koi ek:
            [HAPPY], [FUNNY], [CARING], [CURIOUS], [EXCITED], [CALM]
        """.trimIndent()

        val contents = JSONArray()
        val history = loadHistory()
        for (i in 0 until history.length()) {
            contents.put(history.getJSONObject(i))
        }

        contents.put(
            JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userText)))
            }
        )

        return JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            put("contents", contents)
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.7)
                    put("maxOutputTokens", 120)
                }
            )
        }
    }

    private fun extractTextFromStreamJson(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val candidates = root.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            if (parts.length() == 0) return ""
            parts.getJSONObject(0).optString("text", "")
        } catch (_: Exception) {
            ""
        }
    }

    private fun detectMood(text: String): ChikuMood {
        return when {
            text.contains("[HAPPY]", ignoreCase = true) -> ChikuMood.HAPPY
            text.contains("[FUNNY]", ignoreCase = true) -> ChikuMood.FUNNY
            text.contains("[CARING]", ignoreCase = true) -> ChikuMood.CARING
            text.contains("[CURIOUS]", ignoreCase = true) -> ChikuMood.CURIOUS
            text.contains("[EXCITED]", ignoreCase = true) -> ChikuMood.EXCITED
            else -> ChikuMood.CALM
        }
    }

    private fun stripMoodTag(text: String): String {
        return text
            .replace(Regex("\\[(HAPPY|FUNNY|CARING|CURIOUS|EXCITED|CALM)]", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun loadHistory(): JSONArray {
        return try {
            val raw = prefs.getString(KEY_HISTORY, "[]") ?: "[]"
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    private fun saveHistoryTurn(userText: String, modelText: String) {
        try {
            val history = loadHistory()
            history.put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", userText)))
                }
            )
            history.put(
                JSONObject().apply {
                    put("role", "model")
                    put("parts", JSONArray().put(JSONObject().put("text", modelText)))
                }
            )

            val maxItems = MAX_HISTORY_TURNS * 2
            val trimmed = JSONArray()
            val start = (history.length() - maxItems).coerceAtLeast(0)
            for (i in start until history.length()) {
                trimmed.put(history.getJSONObject(i))
            }
            prefs.edit().putString(KEY_HISTORY, trimmed.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save history: ${e.message}")
        }
    }
}
