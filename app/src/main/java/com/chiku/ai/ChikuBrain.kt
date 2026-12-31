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
        private const val MAX_HISTORY_TURNS = 4

        private val DEFAULT_MODELS = listOf(
            "gemini-2.5-flash",
            "gemini-2.0-flash",
            "gemini-1.5-flash",
            "gemini-1.5-pro"
        )

        @Volatile
        private var cachedWorkingModel: String? = null

        @Volatile
        private var discoveredModels: List<String> = emptyList()

        private fun getActiveApiKey(context: Context, fallbackKey: String = ""): String {
            val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_GEMINI_API, "")
                ?.trim()
                .orEmpty()
            return saved.ifEmpty { fallbackKey.trim() }
        }

        private fun readStreamSafely(conn: HttpURLConnection): String {
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            if (stream == null) return ""
            return BufferedReader(InputStreamReader(stream)).use { it.readText() }
        }

        private fun discoverAvailableModels(apiKey: String): List<String> {
            return try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5000
                    readTimeout = 8000
                }
                val code = conn.responseCode
                val response = readStreamSafely(conn)
                if (code !in 200..299) {
                    Log.e(TAG, "discoverModels HTTP $code: $response")
                    return emptyList()
                }
                val arr = JSONObject(response).optJSONArray("models") ?: return emptyList()
                val found = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                    var canGenerate = false
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") {
                            canGenerate = true
                            break
                        }
                    }
                    if (!canGenerate) continue
                    val rawName = obj.optString("name", "").removePrefix("models/").trim()
                    if (rawName.contains("gemini", ignoreCase = true) &&
                        !rawName.contains("embedding", ignoreCase = true) &&
                        !rawName.contains("tts", ignoreCase = true)
                    ) {
                        found.add(rawName)
                    }
                }
                // Prioritize fastest flash models first
                val sorted = found.sortedWith(
                    compareByDescending<String> { it.contains("flash", ignoreCase = true) }
                        .thenByDescending { it.contains("lite", ignoreCase = true) }
                        .thenByDescending { it }
                )
                Log.d(TAG, "Discovered models for key: $sorted")
                if (sorted.isNotEmpty()) {
                    discoveredModels = sorted
                }
                sorted
            } catch (e: Exception) {
                Log.e(TAG, "discoverModels error: ${e.message}")
                emptyList()
            }
        }

        private fun getOrderedModels(apiKey: String): List<String> {
            val baseList = if (discoveredModels.isNotEmpty()) {
                discoveredModels
            } else {
                discoverAvailableModels(apiKey).ifEmpty { DEFAULT_MODELS }
            }
            val cached = cachedWorkingModel
            return if (cached != null && baseList.contains(cached)) {
                listOf(cached) + baseList.filter { it != cached }
            } else {
                baseList
            }
        }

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
            val key = getActiveApiKey(context)
            if (key.isEmpty()) {
                Log.e(TAG, "transcribeAudio: API key is empty")
                return null
            }
            val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
            val body = JSONObject().put(
                "contents", JSONArray().put(
                    JSONObject().put(
                        "parts", JSONArray()
                            .put(JSONObject().put("text", "Transcribe in Hinglish/Hindi/English. ONLY spoken text. Empty if silent."))
                            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/wav").put("data", base64Audio)))
                    )
                )
            )

            for (model in getOrderedModels(key)) {
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5000
                        readTimeout = 10000
                        setRequestProperty("Content-Type", "application/json")
                        doOutput = true
                    }
                    OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                    val code = conn.responseCode
                    val response = readStreamSafely(conn)
                    if (code !in 200..299) {
                        Log.e(TAG, "transcribeAudio [$model] HTTP $code: $response")
                        continue
                    }
                    cachedWorkingModel = model
                    val text = JSONObject(response).optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                        ?.optString("text")?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        Log.d(TAG, "transcribeAudio success [$model]: $text")
                        return text
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "transcribeAudio [$model] error: ${e.message}")
                }
            }
            return null
        }

        fun processQuery(context: Context, prompt: String): String {
            val key = getActiveApiKey(context)
            if (key.isEmpty()) return "Boss, pehle Settings mein Gemini API key daal do."
            val body = JSONObject().apply {
                put(
                    "system_instruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put(
                                "text",
                                "Tum Chiku AI ho — ultra-fast, sweet, natural Hinglish mein 1 short sentence mein jawab do."
                            )
                        )
                    )
                )
                put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.6)
                        put("maxOutputTokens", 70)
                    }
                )
            }

            for (model in getOrderedModels(key)) {
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5000
                        readTimeout = 10000
                        setRequestProperty("Content-Type", "application/json")
                        doOutput = true
                    }
                    OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                    val code = conn.responseCode
                    val response = readStreamSafely(conn)
                    if (code !in 200..299) {
                        Log.e(TAG, "processQuery [$model] HTTP $code")
                        continue
                    }
                    cachedWorkingModel = model
                    val text = JSONObject(response).optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                        ?.optString("text")?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        return text
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "processQuery [$model] error: ${e.message}")
                }
            }
            return "API error aaya hai, key ya internet check karo Boss."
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
            } catch (e: Exception) {
                Log.e(TAG, "Error indexing apps: ${e.message}")
            }
        }
    }

    private fun tryFastLocalAction(userText: String, onDone: (BrainReply) -> Unit): Boolean {
        val lower = userText.trim().lowercase()

        if (lower.contains("right scroll") || lower.contains("aage scroll") || lower.contains("next page")) {
            ChikuAccessibilityService.instance?.swipeHorizontal(swipeToRightPage = true)
            onDone(BrainReply("Right swipe done!", ChikuMood.HAPPY, true))
            return true
        }
        if (lower.contains("left scroll") || lower.contains("peeche scroll") || lower.contains("previous page")) {
            ChikuAccessibilityService.instance?.swipeHorizontal(swipeToRightPage = false)
            onDone(BrainReply("Left swipe done!", ChikuMood.HAPPY, true))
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
                    onDone(BrainReply("$cleanedQuery dhoondh rahi hoon...", ChikuMood.CURIOUS, true))
                    service.findAndClickAppSmart(cleanedQuery) { }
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
            val activeKey = getActiveApiKey(context, apiKey)
            if (activeKey.isEmpty()) {
                val msg = "Boss, pehle Gemini API key save kar do."
                mainHandler.post {
                    onChunk(msg)
                    onComplete(BrainReply(msg, ChikuMood.CARING, false))
                }
                return@execute
            }

            val payload = buildGeminiPayload(userText)

            for (model in getOrderedModels(activeKey)) {
                val fullReply = StringBuilder()
                val pendingChunk = StringBuilder()

                try {
                    val urlStr =
                        "https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse&key=$activeKey"
                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5000
                        readTimeout = 12000
                        setRequestProperty("Content-Type", "application/json")
                        doOutput = true
                    }

                    OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }

                    val code = conn.responseCode
                    if (code !in 200..299) {
                        Log.e(TAG, "Streaming [$model] HTTP $code")
                        continue
                    }

                    cachedWorkingModel = model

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
                                    pendingChunk.length >= 14
                                ) {
                                    val emit = pendingChunk.toString().trim()
                                    pendingChunk.clear()
                                    val cleanEmit = stripMoodTag(emit)
                                    if (cleanEmit.isNotEmpty()) {
                                        mainHandler.post { onChunk(cleanEmit) }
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
                    if (rawText.isNotEmpty()) {
                        val detectedMood = detectMood(rawText)
                        val cleanText = stripMoodTag(rawText).ifEmpty { "Haan bhai, sun rahi hoon!" }
                        saveHistoryTurn(userText, cleanText)
                        mainHandler.post {
                            onComplete(BrainReply(cleanText, detectedMood, false))
                        }
                        return@execute
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Streaming [$model] failed: ${e.message}")
                }
            }

            val fallbackReply = processQuery(context, userText)
            saveHistoryTurn(userText, fallbackReply)
            mainHandler.post {
                onChunk(fallbackReply)
                onComplete(BrainReply(fallbackReply, ChikuMood.CARING, false))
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
            Tum Chiku AI ho — ultra-fast, pyaari, natural companion.
            Hamesha 1 short sentence mein natural Hinglish mein jawab do.
            Shuruat mein mood tag lagao: [HAPPY], [FUNNY], [CARING], [CURIOUS], [EXCITED], [CALM]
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
                    put("temperature", 0.6)
                    put("maxOutputTokens", 70)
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
