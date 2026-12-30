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
                val base64Audio = android.util.Base64.encodeToString(wavBytes, android.util.Base64.NO_WRAP)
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
