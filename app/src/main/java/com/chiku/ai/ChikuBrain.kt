package com.chiku.ai

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

object ChikuBrain {

    const val PREFS_NAME = "chiku_prefs"
    const val KEY_GEMINI_API = "gemini_api_key"
    const val KEY_VOICE_LANG = "voice_language"

    private const val GEMINI_MODEL = "gemini-3.5-flash-lite"
    private const val MAX_HISTORY_PAIRS = 4
    private const val USER_AGENT = "ChikuAI/1.0 (Android Assistant)"
    private const val REBOOT_CONFIRM_WINDOW_MS = 30_000L

    private val historyLock = Any()
    private val conversationHistory = mutableListOf<Pair<String, String>>()
    private val actionTagRegex = Regex("\\[ACTION:([A-Z_]+)(?:\\|([^\\]]*))?\\]")
    private val lightWordRegex = Regex("\\b(flashlight|torch|flash light|light|batti)\\b")

    @Volatile
    private var pendingRebootMode: String? = null

    @Volatile
    private var pendingRebootTime: Long = 0L

    private data class ActionResult(val ok: Boolean, val message: String)
    private data class GeminiResult(val text: String?, val authError: Boolean = false)

    fun clearHistory() {
        synchronized(historyLock) {
            conversationHistory.clear()
        }
    }

    suspend fun processQuery(context: Context, rawInput: String): String = withContext(Dispatchers.IO) {
        val original = rawInput.trim()
        if (original.isEmpty()) {
            return@withContext "Kuch bolo ya type karo Boss, main sun rahi hoon!"
        }

        val cleaned = stripWakeWord(original)
        if (cleaned.isEmpty()) {
            return@withContext "Haan Boss, bolo! Kya help karu?"
        }

        val apiKey = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_API, "")
            ?.trim()
            .orEmpty()

        val normalizedLower = normalizeHindiKeywords(cleaned.lowercase(Locale.getDefault()))

        // 1. Instant offline + Root + Accessibility device commands
        handleDeviceCommand(context, cleaned, normalizedLower, apiKey.isNotEmpty())?.let {
            return@withContext it
        }

        // 2. Quick offline math calculator
        handleMathCommand(normalizedLower)?.let { return@withContext it }

        // 3. Screen reading request (Accessibility, auto-enabled via Root if available)
        val wantsScreenRead = normalizedLower.contains("read screen") ||
            normalizedLower.contains("screen padho") ||
            normalizedLower.contains("screen par kya") ||
            normalizedLower.contains("screen pe kya") ||
            normalizedLower.contains("what is on my screen") ||
            normalizedLower.contains("what's on screen")

        var screenSnapshot: String? = null
        if (wantsScreenRead) {
            val access = ChikuAccessibilityService.instance
            if (access == null) {
                if (ChikuRoot.isRootAvailable()) {
                    ChikuRoot.enableAccessibilityOnly(context)
                    return@withContext "Accessibility auto-ON kar diya Boss! 2 second baad phir poochho."
                }
                return@withContext "Screen padhne ke liye Accessibility ON karo Boss!"
            }
            val text = access.readScreenText()
            if (text.isBlank()) return@withContext "Screen par abhi koi text nahi mila Boss!"
            if (apiKey.isEmpty()) {
                return@withContext shortenForBubble("Screen par yeh likha hai: $text")
            }
            screenSnapshot = text
        }

        // 4. Gemini AI with Hybrid Root + Accessibility Action Execution
        if (apiKey.isNotEmpty()) {
            val geminiResult = askGemini(apiKey, cleaned, screenSnapshot)
            if (geminiResult.text != null) {
                return@withContext processGeminiActions(context, geminiResult.text)
            }
            if (geminiResult.authError) {
                val offline = handleOfflineChat(normalizedLower)
                return@withContext offline ?: "Boss, Gemini API Key invalid ya quota khatam lag raha hai. Settings mein key check kar lo!"
            }
        }

        // 5. Smart offline conversational replies
        handleOfflineChat(normalizedLower)?.let { return@withContext it }

        // 6. Zero-key web knowledge lookup (DuckDuckGo + Wikipedia)
        askDuckDuckGo(cleaned)?.let { return@withContext it }
        askWikipedia(cleaned, looksHindi(original))?.let { return@withContext it }

        return@withContext "Boss, abhi iska jawab nahi mila! Internet ON rakho ya Gemini Key save kar do—phir main phone control aur smart answers dono karungi."
    }

    private fun stripWakeWord(text: String): String {
        val wakeRegex = Regex(
            pattern = "^(hey|ok|okay|hi|hello|sun|suno|are|oye|हे|सुनो|अरे)?\\s*(chiku|चीकू|चिकू)[,!.\\s]*",
            option = RegexOption.IGNORE_CASE
        )
        return text.replace(wakeRegex, "").trim()
    }

    private fun looksHindi(text: String): Boolean = text.any { it in '\u0900'..'\u097F' }

    private fun normalizeHindiKeywords(input: String): String {
        var s = input
        val replacements = listOf(
            "मोबाइल डेटा" to "mobile data",
            "एयरप्लेन मोड" to "airplane mode",
            "फ्लाइट मोड" to "airplane mode",
            "डेटा" to "mobile data",
            "फ्लैश लाइट" to "flashlight",
            "फ्लैशलाइट" to "flashlight",
            "बंद कर दो" to "band karo",
            "बंद कर दे" to "band kar de",
            "बंद करो" to "band karo",
            "बंद" to "band",
            "चालू कर दो" to "on",
            "चालू करो" to "on",
            "चालू" to "on",
            "खोल दो" to "khol do",
            "खोल दे" to "khol de",
            "खोलो" to "kholo",
            "ओपन करो" to "open karo",
            "ओपन" to "open",
            "बढ़ा दो" to "up",
            "बढ़ाओ" to "up",
            "कम कर दो" to "down",
            "कम करो" to "down",
            "स्क्रीन लॉक" to "lock screen",
            "लॉक स्क्रीन" to "lock screen",
            "लॉक करो" to "lock screen",
            "स्प्लिट स्क्रीन" to "split screen",
            "स्क्रॉल डाउन" to "scroll down",
            "नीचे स्क्रॉल" to "scroll down",
            "ऊपर स्क्रॉल" to "scroll up",
            "स्क्रीन पढ़ो" to "read screen",
            "होम स्क्रीन" to "home screen",
            "यूट्यूब" to "youtube",
            "व्हाट्सऐप" to "whatsapp",
            "व्हाट्सएप" to "whatsapp",
            "इंस्टाग्राम" to "instagram",
            "इंस्टा" to "instagram",
            "फेसबुक" to "facebook",
            "टेलीग्राम" to "telegram",
            "स्पॉटिफाई" to "spotify",
            "कैमरा" to "camera",
            "सेटिंग्स" to "settings",
            "सेटिंग" to "settings",
            "क्रोम" to "chrome",
            "गूगल" to "google",
            "मैप्स" to "maps",
            "मैप" to "maps",
            "गैलरी" to "gallery",
            "कैलकुलेटर" to "calculator",
            "टॉर्च" to "torch",
            "लाइट" to "light",
            "बत्ती" to "light",
            "जलाओ" to "on",
            "जला" to "on",
            "ऑन" to "on",
            "बुझाओ" to "off",
            "ऑफ" to "off",
            "आवाज़" to "volume",
            "आवाज" to "volume",
            "वॉल्यूम" to "volume",
            "तेज़" to "up",
            "तेज" to "up",
            "धीमी" to "down",
            "फुल" to "full",
            "मीडियम" to "medium",
            "म्यूट" to "mute",
            "साइलेंट" to "mute",
            "होम" to "home",
            "वापस" to "back",
            "पीछे" to "back",
            "बैक" to "back",
            "रीसेंट" to "recents",
            "नोटिफिकेशन" to "notifications",
            "स्क्रीनशॉट" to "screenshot",
            "रीस्टार्ट" to "reboot",
            "रीबूट" to "reboot",
            "रिकवरी" to "recovery",
            "टाइम" to "time",
            "समय" to "time",
            "तारीख" to "date",
            "डेट" to "date",
            "बैटरी" to "battery",
            "चार्जिंग" to "charging",
            "वाई-फाई" to "wifi",
            "वाईफाई" to "wifi",
            "ब्लूटूथ" to "bluetooth",
            "ब्राइटनेस" to "brightness",
            "रोशनी" to "brightness",
            "प्रतिशत" to "%",
            "परसेंट" to "%",
            "कॉल करो" to "call"
        )
        for ((hi, en) in replacements) {
            s = s.replace(hi, en)
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun handleDeviceCommand(
        context: Context,
        raw: String,
        lower: String,
        hasApiKey: Boolean
    ): String? {
        // 0. Pending reboot confirmation (prevents accidental restarts from voice noise)
        val pendingMode = pendingRebootMode
        if (pendingMode != null && System.currentTimeMillis() - pendingRebootTime <= REBOOT_CONFIRM_WINDOW_MS) {
            if (lower.contains("cancel") || lower.contains("mat karo") || lower.contains("rehne do") ||
                lower == "no" || lower == "nahi"
            ) {
                pendingRebootMode = null
                return "Reboot cancel kar diya Boss!"
            }
            if (lower.contains("confirm") || lower.contains("haan reboot") || lower.contains("yes reboot") ||
                lower.contains("haan restart") || lower.contains("yes restart")
            ) {
                pendingRebootMode = null
                val res = ChikuRoot.rebootDevice(pendingMode)
                return if (res.ok) "Phone reboot ho raha hai Boss!" else "Reboot ke liye Root access chahiye Boss!"
            }
        } else if (pendingMode != null) {
            pendingRebootMode = null
        }

        // 1. Root 1-tap Auto-Setup command (FIXED: .output instead of .message)
        if (lower.contains("root setup") || lower.contains("auto setup") ||
            lower.contains("permissions on") || lower.contains("accessibility on")
        ) {
            return ChikuRoot.autoGrantAllAndEnableAccessibility(context).output
        }

        // 2. Airplane / Flight Mode (checked BEFORE flashlight so "flight" never triggers "light")
        if (lower.contains("airplane") || lower.contains("flight mode") || lower.contains("aeroplane")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable")
            if (turnOn && !turnOff) return setAirplaneModeHybrid(context, true).message
            if (turnOff) return setAirplaneModeHybrid(context, false).message
            return launchIntentSafe(
                context,
                Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
                "Airplane mode settings khol di Boss!"
            ).message
        }

        // 3. Flashlight / Torch (word-boundary regex avoids matching words like "flight" or "highlight")
        if (lightWordRegex.containsMatchIn(lower)) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("jala") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("bujha") || lower.contains("stop")
            if (turnOn && !turnOff) return toggleFlashlight(context, true).message
            if (turnOff) return toggleFlashlight(context, false).message
        }

        // 4. Wi-Fi ON/OFF (Root direct toggle)
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setWifiHybrid(context, true).message
            if (turnOff) return setWifiHybrid(context, false).message
            return openWifiPanel(context).message
        }

        // 5. Mobile Data ON/OFF (Root direct toggle)
        if (lower.contains("mobile data") || lower.contains("cellular data") ||
            Regex("\\bdata\\b").containsMatchIn(lower) || Regex("\\binternet\\b").containsMatchIn(lower)
        ) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setMobileDataHybrid(context, true).message
            if (turnOff) return setMobileDataHybrid(context, false).message
        }

        // 6. Bluetooth ON/OFF (Root direct toggle)
        if (lower.contains("bluetooth")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setBluetoothHybrid(context, true).message
            if (turnOff) return setBluetoothHybrid(context, false).message
            return launchIntentSafe(
                context,
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "Bluetooth settings khol di Boss!"
            ).message
        }

        // 7. Brightness exact % / up / down (Root direct control)
        if (lower.contains("brightness") || lower.contains("roshni") || lower.contains("chamak")) {
            val pctMatch = Regex("(\\d{1,3})\\s*%?").find(lower)
            return when {
                pctMatch != null -> setBrightnessHybrid(context, pctMatch.groupValues[1].toInt()).message
                lower.contains("full") || lower.contains("max") -> setBrightnessHybrid(context, 100).message
                lower.contains("low") || lower.contains("min") || lower.contains("dim") -> setBrightnessHybrid(context, 15).message
                lower.contains("medium") || lower.contains("half") || lower.contains("aadhi") -> setBrightnessHybrid(context, 50).message
                lower.contains("up") || lower.contains("badha") || lower.contains("tez") || lower.contains("high") ->
                    adjustBrightnessHybrid(context, +20).message
                lower.contains("down") || lower.contains("kam") ->
                    adjustBrightnessHybrid(context, -20).message
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display/Brightness settings khol di Boss!"
                ).message
            }
        }

        // 8. Volume controls
        if (lower.contains("volume") || lower.contains("awaz") || lower.contains("aawaz") || lower.contains("sound")) {
            return when {
                lower.contains("max") || lower.contains("full") -> controlVolume(context, "max").message
                lower.contains("up") || lower.contains("badha") || lower.contains("tez") || lower.contains("high") ->
                    controlVolume(context, "up").message
                lower.contains("down") || lower.contains("kam") || lower.contains("low") || lower.contains("dhim") ->
                    controlVolume(context, "down").message
                lower.contains("mute") || lower.contains("silent") || lower.contains("band") ->
                    controlVolume(context, "mute").message
                else -> null
            }
        }

        // 9. Hybrid Navigation & Global Controls (Accessibility + Root backup)
        if (lower == "go home" || lower == "home" || lower == "home screen" || lower.contains("home jao")) {
            return performHybridNav("Home screen", { it.performHome() }, { ChikuRoot.keyEvent(3).ok }).message
        }
        if (lower == "go back" || lower == "back" || lower == "wapas" || lower.contains("piche jao") || lower.contains("back jao")) {
            return performHybridNav("Back", { it.performBack() }, { ChikuRoot.keyEvent(4).ok }).message
        }
        if (lower.contains("recent app") || lower == "recents" || lower.contains("background app")) {
            return performHybridNav("Recent apps", { it.performRecents() }, { ChikuRoot.keyEvent(187).ok }).message
        }
        if (lower.contains("open notification") || lower.contains("notification kholo") ||
            lower == "notifications" || lower == "notification"
        ) {
            return performHybridNav("Notifications", { it.performNotifications() }, { ChikuRoot.expandNotifications().ok }).message
        }
        if (lower.contains("quick settings") || lower.contains("control center")) {
            return performHybridNav("Quick Settings", { it.performQuickSettings() }, { ChikuRoot.expandQuickSettings().ok }).message
        }
        if (lower.contains("screenshot") || lower.contains("screen shot")) {
            return takeScreenshotHybrid(context).message
        }
        if (lower.contains("lock screen") || lower.contains("phone lock") || lower == "lock") {
            return lockScreenHybrid().message
        }
        if (lower.contains("split screen")) {
            return performHybridNav("Split screen", { it.performSplitScreen() }, { false }).message
        }
        if (lower.contains("power menu")) {
            return performHybridNav("Power menu", { it.performPowerDialog() }, { false }).message
        }
        if (lower.contains("scroll down") || lower.contains("niche scroll") || lower.contains("neeche scroll")) {
            return scrollHybrid(context, true).message
        }
        if (lower.contains("scroll up") || lower.contains("upar scroll")) {
            return scrollHybrid(context, false).message
        }

        // 10. Reboot / Recovery (safe 2-step confirmation)
        if (lower.contains("reboot") || lower.contains("restart phone") || lower.contains("phone restart")) {
            if (!ChikuRoot.isRootAvailable()) {
                return "Reboot ke liye Magisk/KernelSU mein Chiku AI ko Root allow karo Boss!"
            }
            val mode = if (lower.contains("recovery")) "recovery" else "normal"
            pendingRebootMode = mode
            pendingRebootTime = System.currentTimeMillis()
            val label = if (mode == "recovery") "Recovery mode mein reboot" else "Phone reboot"
            return "$label karne ke liye 30 second mein 'confirm reboot' bolo ya likho Boss!"
        }

        // 11. Time, Date & Battery
        if (lower.contains("time") || lower.contains("samay") || lower.contains("kitne baje") || lower.contains("baja hai")) {
            val time = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return "Abhi $time ho rahe hain Boss!"
        }
        if (lower.contains("date") || lower.contains("tarikh") || lower.contains("taareekh") || lower.contains("aaj kya din")) {
            val date = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date())
            return "Aaj $date hai Boss!"
        }
        if (lower.contains("battery") || lower.contains("charging") || lower.contains("charge kitna")) {
            return getBatteryInfo(context)
        }

        // 12. Dial Phone Number
        val dialRegex = Regex("(?:call|dial|phone lagao|call karo)\\s+([+]?[0-9][0-9\\s-]{4,})")
        dialRegex.find(lower)?.let { match ->
            return dialNumber(context, match.groupValues[1]).message
        }

        // 13. YouTube & Google search
        extractYouTubeQuery(raw)?.let { return openYouTubeSearch(context, it).message }
        extractGoogleQuery(raw)?.let { return openGoogleSearch(context, it).message }

        // 14. Close / Force-Stop App (Root power!)
        extractCloseAppName(lower)?.let { target ->
            val closeResult = closeAppByName(context, target)
            if (closeResult != null) return closeResult
            if (!hasApiKey) return "'$target' app phone mein nahi mila Boss!"
        }

        // 15. Direct Open App (falls back to Gemini when natural phrasing/typo isn't matched locally)
        extractAppName(lower)?.let { target ->
            val direct = tryOpenAppDirect(context, target)
            if (direct != null) return direct
            if (!hasApiKey) return "'$target' app phone mein nahi mila Boss!"
        }

        return null
    }

    private suspend fun processGeminiActions(context: Context, rawGeminiReply: String): String {
        val matches = actionTagRegex.findAll(rawGeminiReply).toList()
        val spokenText = rawGeminiReply.replace(actionTagRegex, "").replace(Regex("\\s+"), " ").trim()

        if (matches.isEmpty()) {
            return spokenText.ifEmpty { "Haan Boss, bolo!" }
        }

        var lastResult: ActionResult? = null
        var firstError: String? = null
        var previousWasAppOpen = false

        for (match in matches) {
            val type = match.groupValues[1].trim()
            val param = match.groupValues[2].trim()

            if (previousWasAppOpen) {
                delay(1500L)
            } else if (lastResult != null) {
                delay(650L)
            }

            val res = executeAction(context, type, param)
            lastResult = res
            if (!res.ok && firstError == null) {
                firstError = res.message
            }
            previousWasAppOpen = (type == "OPEN_APP" || type == "YOUTUBE_SEARCH" || type == "GOOGLE_SEARCH")
        }

        return when {
            firstError != null -> firstError
            spokenText.isNotEmpty() -> spokenText
            lastResult != null -> lastResult.message
            else -> "Done Boss!"
        }
    }

    private fun executeAction(context: Context, type: String, param: String): ActionResult {
        val pLower = param.lowercase(Locale.getDefault()).trim()
        return when (type) {
            "OPEN_APP" -> openAppByName(context, normalizeHindiKeywords(pLower))
            "CLOSE_APP" -> {
                val msg = closeAppByName(context, normalizeHindiKeywords(pLower))
                if (msg != null) ActionResult(!msg.contains("Root") && !msg.contains("safe nahi") && !msg.contains("fail") && !msg.contains("band nahi"), msg)
                else ActionResult(false, "'$param' app phone mein nahi mila Boss!")
            }
            "YOUTUBE_SEARCH" -> openYouTubeSearch(context, param)
            "GOOGLE_SEARCH" -> openGoogleSearch(context, param)
            "DIAL" -> dialNumber(context, param)
            "TORCH" -> toggleFlashlight(context, pLower == "on" || pLower == "true")
            "WIFI" -> when (pLower) {
                "on", "true", "enable" -> setWifiHybrid(context, true)
                "off", "false", "disable" -> setWifiHybrid(context, false)
                else -> openWifiPanel(context)
            }
            "DATA" -> setMobileDataHybrid(context, pLower != "off" && pLower != "false" && pLower != "disable")
            "BLUETOOTH" -> when (pLower) {
                "on", "true", "enable" -> setBluetoothHybrid(context, true)
                "off", "false", "disable" -> setBluetoothHybrid(context, false)
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                )
            }
            "AIRPLANE" -> when (pLower) {
                "on", "true", "enable" -> setAirplaneModeHybrid(context, true)
                "off", "false", "disable" -> setAirplaneModeHybrid(context, false)
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
                    "Airplane mode settings khol di Boss!"
                )
            }
            "BRIGHTNESS" -> {
                val num = Regex("(\\d{1,3})").find(pLower)?.groupValues?.get(1)?.toIntOrNull()
                when {
                    num != null -> setBrightnessHybrid(context, num)
                    pLower == "up" -> adjustBrightnessHybrid(context, +20)
                    pLower == "down" -> adjustBrightnessHybrid(context, -20)
                    pLower == "max" || pLower == "full" -> setBrightnessHybrid(context, 100)
                    pLower == "min" || pLower == "low" -> setBrightnessHybrid(context, 15)
                    else -> launchIntentSafe(
                        context,
                        Intent(Settings.ACTION_DISPLAY_SETTINGS),
                        "Display settings khol di Boss!"
                    )
                }
            }
            "VOLUME" -> controlVolume(context, pLower)
            "HOME" -> performHybridNav("Home screen", { it.performHome() }, { ChikuRoot.keyEvent(3).ok })
            "BACK" -> performHybridNav("Back", { it.performBack() }, { ChikuRoot.keyEvent(4).ok })
            "RECENTS" -> performHybridNav("Recent apps", { it.performRecents() }, { ChikuRoot.keyEvent(187).ok })
            "NOTIFICATIONS" -> performHybridNav("Notifications", { it.performNotifications() }, { ChikuRoot.expandNotifications().ok })
            "QUICK_SETTINGS" -> performHybridNav("Quick Settings", { it.performQuickSettings() }, { ChikuRoot.expandQuickSettings().ok })
            "SCREENSHOT" -> takeScreenshotHybrid(context)
            "LOCK_SCREEN" -> lockScreenHybrid()
            "POWER_MENU" -> performHybridNav("Power menu", { it.performPowerDialog() }, { false })
            "SPLIT_SCREEN" -> performHybridNav("Split screen", { it.performSplitScreen() }, { false })
            "SCROLL" -> scrollHybrid(context, !pLower.equals("up", true))
            "CLICK_TEXT" -> performClickText(context, param)
            "TYPE_TEXT" -> performTypeText(context, param)
            "SETTINGS" -> launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!")
            "AUTO_SETUP" -> {
                val res = ChikuRoot.autoGrantAllAndEnableAccessibility(context)
                ActionResult(res.ok, res.output)
            }
            else -> ActionResult(false, "Ye action abhi supported nahi hai Boss.")
        }
    }

    // ---------- HYBRID ROOT + ACCESSIBILITY HELPERS ----------

    private fun performHybridNav(
        label: String,
        accessibilityBlock: (ChikuAccessibilityService) -> Boolean,
        rootBlock: () -> Boolean
    ): ActionResult {
        val access = ChikuAccessibilityService.instance
        if (access != null && accessibilityBlock(access)) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        if (ChikuRoot.isRootAvailable() && rootBlock()) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        return ActionResult(false, "$label ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun scrollHybrid(context: Context, forward: Boolean): ActionResult {
        val label = if (forward) "Scroll down" else "Scroll up"
        val access = ChikuAccessibilityService.instance
        if (access != null && access.scrollScreen(forward)) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        if (ChikuRoot.isRootAvailable()) {
            val metrics = context.resources.displayMetrics
            val cx = (metrics.widthPixels * 0.5f).toInt()
            val startY = (metrics.heightPixels * if (forward) 0.72f else 0.30f).toInt()
            val endY = (metrics.heightPixels * if (forward) 0.28f else 0.72f).toInt()
            if (ChikuRoot.swipe(cx, startY, cx, endY, 320).ok) {
                return ActionResult(true, "$label kar diya Boss!")
            }
        }
        return ActionResult(false, "Scroll ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun takeScreenshotHybrid(context: Context): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.takeScreenshot(context)
            if (res.ok) return ActionResult(true, res.output)
        }
        val access = ChikuAccessibilityService.instance
        if (access != null && access.performScreenshot()) {
            return ActionResult(true, "Screenshot le liya Boss!")
        }
        return ActionResult(false, "Screenshot ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun lockScreenHybrid(): ActionResult {
        if (ChikuRoot.isRootAvailable() && ChikuRoot.lockScreen().ok) {
            return ActionResult(true, "Screen lock kar di Boss!")
        }
        val access = ChikuAccessibilityService.instance
        if (access != null && access.performLockScreen()) {
            return ActionResult(true, "Screen lock kar di Boss!")
        }
        return ActionResult(false, "Screen lock ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun setWifiHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setWifi(enable)
            if (res.ok) return ActionResult(true, if (enable) "Wi-Fi ON kar diya Boss!" else "Wi-Fi OFF kar diya Boss!")
        }
        return openWifiPanel(context)
    }

    private fun setMobileDataHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setMobileData(enable)
            if (res.ok) return ActionResult(true, if (enable) "Mobile Data ON kar diya Boss!" else "Mobile Data OFF kar diya Boss!")
        }
        val fallbackIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
        }
        return launchIntentSafe(
            context,
            fallbackIntent,
            "Direct data toggle ke liye Root chahiye — Internet panel khol diya Boss!"
        )
    }

    private fun setBluetoothHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setBluetooth(enable)
            if (res.ok) return ActionResult(true, if (enable) "Bluetooth ON kar diya Boss!" else "Bluetooth OFF kar diya Boss!")
        }
        return launchIntentSafe(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS), "Bluetooth settings khol di Boss!")
    }

    private fun setAirplaneModeHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setAirplaneMode(enable)
            if (res.ok) return ActionResult(true, if (enable) "Airplane Mode ON kar diya Boss!" else "Airplane Mode OFF kar diya Boss!")
        }
        return launchIntentSafe(
            context,
            Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
            "Airplane mode settings khol di Boss!"
        )
    }

    private fun setBrightnessHybrid(context: Context, percent: Int): ActionResult {
        val safePct = percent.coerceIn(1, 100)
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setBrightnessPercent(safePct)
            if (res.ok) return ActionResult(true, "Brightness $safePct% kar di Boss!")
        }
        return launchIntentSafe(
            context,
            Intent(Settings.ACTION_DISPLAY_SETTINGS),
            "Brightness ke liye Root chahiye — Display settings khol di Boss!"
        )
    }

    private fun adjustBrightnessHybrid(context: Context, deltaPct: Int): ActionResult {
        val currentRaw = try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        } catch (_: Exception) {
            128
        }
        val currentPct = (currentRaw * 100 / 255).coerceIn(5, 100)
        return setBrightnessHybrid(context, (currentPct + deltaPct).coerceIn(5, 100))
    }

    private fun performClickText(context: Context, target: String): ActionResult {
        val service = ChikuAccessibilityService.instance
        if (service == null) {
            if (ChikuRoot.isRootAvailable()) {
                ChikuRoot.enableAccessibilityOnly(context)
                return ActionResult(false, "Accessibility auto-ON kar diya Boss! 2 second baad phir try karo.")
            }
            return ActionResult(false, "Button click ke liye Accessibility ON karo Boss!")
        }
        return if (service.clickTextOnScreen(target)) {
            ActionResult(true, "'$target' par click kar diya Boss!")
        } else {
            ActionResult(false, "Screen par '$target' button nahi mila Boss.")
        }
    }

    private fun performTypeText(context: Context, text: String): ActionResult {
        val service = ChikuAccessibilityService.instance
        if (service == null) {
            if (ChikuRoot.isRootAvailable()) {
                ChikuRoot.enableAccessibilityOnly(context)
                return ActionResult(false, "Accessibility auto-ON kar diya Boss! 2 second baad phir try karo.")
            }
            return ActionResult(false, "Type karne ke liye Accessibility ON karo Boss!")
        }
        return if (service.typeTextOnScreen(text)) {
            ActionResult(true, "'$text' type kar diya Boss!")
        } else {
            ActionResult(false, "Screen par koi active text box nahi mila Boss.")
        }
    }

    private fun toggleFlashlight(context: Context, enable: Boolean): ActionResult {
        return try {
            val camManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var backFlashId: String? = null
            var anyFlashId: String? = null
            for (id in camManager.cameraIdList) {
                val chars = camManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    if (anyFlashId == null) anyFlashId = id
                    if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                        backFlashId = id
                        break
                    }
                }
            }
            val camId = backFlashId ?: anyFlashId
            if (camId != null) {
                camManager.setTorchMode(camId, enable)
                ActionResult(true, if (enable) "Flashlight ON kar di Boss!" else "Flashlight OFF kar di Boss!")
            } else {
                ActionResult(false, "Is phone mein flashlight nahi mili Boss.")
            }
        } catch (_: Exception) {
            ActionResult(false, "Flashlight control nahi ho paya Boss.")
        }
    }

    private fun controlVolume(context: Context, mode: String): ActionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return try {
            when (mode) {
                "max", "full" -> {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Media volume full kar diya Boss!")
                }
                "up" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Volume badha diya Boss!")
                }
                "down" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Volume kam kar diya Boss!")
                }
                "mute", "silent" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Media mute kar diya Boss!")
                }
                else -> ActionResult(false, "Volume command samajh nahi aaya Boss.")
            }
        } catch (_: Exception) {
            ActionResult(false, "Volume change blocked hai (Do Not Disturb check karo Boss).")
        }
    }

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
        } catch (_: Exception) {
            "Battery check karne mein error aaya."
        }
    }

    private fun dialNumber(context: Context, rawDigits: String): ActionResult {
        val digits = rawDigits.replace(Regex("[^+0-9]"), "")
        if (digits.length < 3) return ActionResult(false, "Valid phone number bolo Boss!")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")),
            "$digits dialer mein daal diya Boss!"
        )
    }

    private fun openYouTubeSearch(context: Context, query: String): ActionResult {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")),
            "YouTube par '$query' search kar diya Boss!"
        )
    }

    private fun openGoogleSearch(context: Context, query: String): ActionResult {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")),
            "Google par '$query' khol diya Boss!"
        )
    }

    private fun openWifiPanel(context: Context): ActionResult {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        return launchIntentSafe(context, intent, "Wi-Fi / Internet panel khol diya Boss!")
    }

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

    private fun stripNaturalFillers(raw: String): String {
        return raw.replace(
            Regex("\\b(bhai|yaar|zara|please|plz|ek kaam karo|mere liye|app|the|mera|meri)\\b"),
            " "
        ).replace(Regex("\\s+"), " ").trim()
    }

    private fun extractCloseAppName(lower: String): String? {
        val patterns = listOf(
            Regex("^(?:close|kill|stop|force stop)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:band karo|band kar do|band kar de|band kar|close karo|close kar do|kill karo|kill kar do|stop karo)$")
        )
        val blocked = setOf(
            "light", "torch", "flashlight", "batti", "wifi", "wi-fi", "data", "mobile data",
            "net", "internet", "bluetooth", "airplane", "airplane mode", "flight mode",
            "volume", "awaz", "aawaz", "sound", "screen", "phone", "mobile", "chiku"
        )
        for (p in patterns) {
            p.find(lower)?.let { match ->
                val candidate = stripNaturalFillers(match.groupValues[1])
                if (candidate.isNotEmpty() && candidate !in blocked) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun extractAppName(lower: String): String? {
        val patterns = listOf(
            Regex("^(?:open|launch|start)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:kholo|khol do|khol de|open karo|open kar do|chalu karo|start karo)$")
        )
        val blocked = setOf(
            "light", "torch", "flashlight", "wifi", "wi-fi", "data", "mobile data",
            "bluetooth", "airplane mode", "notifications", "notification", "quick settings"
        )
        for (p in patterns) {
            p.find(lower)?.let { match ->
                val candidate = stripNaturalFillers(match.groupValues[1])
                if (candidate.isNotEmpty() && candidate !in blocked && !candidate.contains("khol kar")) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun resolvePackageByName(context: Context, nameInput: String): Pair<String, String>? {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return null
        val pm = context.packageManager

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
            "calculator" to "com.google.android.calculator",
            "paytm" to "net.one97.paytm",
            "phonepe" to "com.phonepe.app",
            "gpay" to "com.google.android.apps.nbu.paisa.user"
        )

        aliases[name]?.let { pkg ->
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                return pkg to name.replaceFirstChar { it.uppercase() }
            }
        }

        return try {
            val mainIntent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
            val apps = pm.queryIntentActivities(mainIntent, 0)
            val matched = apps.firstOrNull { resolveInfo ->
                val label = resolveInfo.loadLabel(pm).toString().lowercase(Locale.getDefault())
                label == name || label.contains(name)
            }
            if (matched != null) {
                matched.activityInfo.packageName to matched.loadLabel(pm).toString()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun tryOpenAppDirect(context: Context, nameInput: String): String? {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return null

        when {
            name.contains("wifi") || name.contains("wi-fi") || name.contains("internet") ->
                return openWifiPanel(context).message
            name.contains("bluetooth") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                ).message
            name.contains("brightness") || name.contains("display") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display settings khol di Boss!"
                ).message
            name.contains("setting") ->
                return launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!").message
            name.contains("camera") ->
                return launchIntentSafe(
                    context,
                    Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                    "Camera khol diya Boss!"
                ).message
        }

        val resolved = resolvePackageByName(context, name) ?: return null
        val (pkg, label) = resolved
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return "$label start nahi ho paya Boss."
        return launchIntentSafe(context, launch, "$label khol diya Boss!").message
    }

    private fun openAppByName(context: Context, nameInput: String): ActionResult {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return ActionResult(false, "App ka naam bolo Boss!")

        when {
            name.contains("wifi") || name.contains("wi-fi") || name.contains("internet") ->
                return openWifiPanel(context)
            name.contains("bluetooth") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                )
            name.contains("brightness") || name.contains("display") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display settings khol di Boss!"
                )
            name.contains("setting") ->
                return launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!")
            name.contains("camera") ->
                return launchIntentSafe(
                    context,
                    Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                    "Camera khol diya Boss!"
                )
        }

        val resolved = resolvePackageByName(context, name)
            ?: return ActionResult(false, "'$name' app phone mein nahi mila Boss!")
        val (pkg, label) = resolved
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return ActionResult(false, "$label start nahi ho paya Boss.")
        return launchIntentSafe(context, launch, "$label khol diya Boss!")
    }

    private fun closeAppByName(context: Context, nameInput: String): String? {
        val resolved = resolvePackageByName(context, nameInput) ?: return null
        if (!ChikuRoot.isRootAvailable()) {
            return "App force-stop karne ke liye Root access allow karo Boss!"
        }
        val (pkg, label) = resolved
        val res = ChikuRoot.forceStopPackage(pkg)
        return if (res.ok) {
            "$label band kar diya Boss!"
        } else {
            res.output.ifBlank { "$label band nahi ho paya Boss." }
        }
    }

    private fun launchIntentSafe(context: Context, intent: Intent, successMsg: String): ActionResult {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            ActionResult(true, successMsg)
        } catch (_: Exception) {
            val access = ChikuAccessibilityService.instance
            if (access != null) {
                try {
                    access.startActivity(intent)
                    return ActionResult(true, successMsg)
                } catch (_: Exception) {
                }
            }
            ActionResult(false, "App open blocked hua Boss. Overlay permission check kar lo!")
        }
    }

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
            lower.contains("joke") || lower.contains("chutkula") || lower.contains("hasa") -> jokes.random()
            lower.contains("motivat") || lower.contains("quote") || lower.contains("suvichar") -> quotes.random()
            lower.contains("thank") || lower.contains("shukriya") || lower.contains("dhanyawad") -> "Welcome Boss! Hamesha ready hoon."
            lower.contains("love you") || lower.contains("pyaar") -> "Aww, main bhi hamesha tumhare saath hoon Boss!"
            lower.contains("bye") || lower.contains("alvida") -> "Bye Boss! Jab zaroorat ho bas mujhe bula lena."
            lower.contains("help") || lower.contains("kya kar sakti") || lower.contains("commands") ->
                "Main apps open/close, Wi-Fi, Data, Bluetooth, Airplane mode, Brightness %, Torch, Volume, Back/Home/Scroll, Screenshot, Lock, Screen Click/Type, aur AI answers de sakti hoon!"
            else -> null
        }
    }

    private fun askGemini(apiKey: String, prompt: String, screenContext: String?): GeminiResult {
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

            val userPrompt = if (!screenContext.isNullOrBlank()) {
                "User asked: \"$prompt\"\n\nCurrent screen text: $screenContext"
            } else {
                prompt
            }
            contentsArray.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            })

            val systemPrompt = "You are Chiku, a smart, cute Android floating AI assistant with Hybrid Root + Accessibility phone control. " +
                "Reply briefly (1-2 short sentences) in the user's language (natural Hinglish if user speaks Hinglish/Hindi). " +
                "No markdown (*, #, bullets) because replies are spoken aloud.\n" +
                "When the user wants a phone action, prefix your reply with exact tags:\n" +
                "[ACTION:OPEN_APP|app name]\n" +
                "[ACTION:CLOSE_APP|app name]\n" +
                "[ACTION:YOUTUBE_SEARCH|query]\n" +
                "[ACTION:GOOGLE_SEARCH|query]\n" +
                "[ACTION:DIAL|phone digits]\n" +
                "[ACTION:TORCH|on] or [ACTION:TORCH|off]\n" +
                "[ACTION:WIFI|on] or [ACTION:WIFI|off]\n" +
                "[ACTION:DATA|on] or [ACTION:DATA|off]\n" +
                "[ACTION:BLUETOOTH|on] or [ACTION:BLUETOOTH|off]\n" +
                "[ACTION:AIRPLANE|on] or [ACTION:AIRPLANE|off]\n" +
                "[ACTION:BRIGHTNESS|1-100 or up/down/max/min]\n" +
                "[ACTION:VOLUME|up/down/max/mute]\n" +
                "[ACTION:HOME], [ACTION:BACK], [ACTION:RECENTS], [ACTION:NOTIFICATIONS], [ACTION:QUICK_SETTINGS]\n" +
                "[ACTION:SCREENSHOT], [ACTION:LOCK_SCREEN], [ACTION:SPLIT_SCREEN], [ACTION:POWER_MENU]\n" +
                "[ACTION:SCROLL|down] or [ACTION:SCROLL|up]\n" +
                "[ACTION:CLICK_TEXT|visible button label]\n" +
                "[ACTION:TYPE_TEXT|text to type]\n" +
                "[ACTION:SETTINGS], [ACTION:AUTO_SETUP]\n" +
                "Never reboot automatically; if user asks to reboot/restart, ask them to say 'confirm reboot'.\n" +
                "For normal chat or knowledge questions, do NOT output any [ACTION:...] tag."

            val body = JSONObject().apply {
                put("system_instruction", JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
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

            if (code == 400 || code == 401 || code == 403) return GeminiResult(null, authError = true)
            if (code !in 200..299 || responseText.isEmpty()) return GeminiResult(null)

            val json = JSONObject(responseText)
            val candidates = json.optJSONArray("candidates") ?: return GeminiResult(null)
            if (candidates.length() == 0) return GeminiResult(null)
            val parts = candidates.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return GeminiResult(null)

            var rawAnswer: String? = null
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val txt = part.optString("text", "").trim()
                if (txt.isNotEmpty()) {
                    rawAnswer = cleanMarkdown(txt)
                    break
                }
            }

            if (rawAnswer != null) {
                val historyReply = rawAnswer.replace(actionTagRegex, "").replace(Regex("\\s+"), " ").trim()
                if (historyReply.isNotEmpty()) {
                    synchronized(historyLock) {
                        conversationHistory.add("user" to prompt)
                        conversationHistory.add("model" to historyReply)
                        while (conversationHistory.size > MAX_HISTORY_PAIRS * 2) {
                            conversationHistory.removeAt(0)
                        }
                    }
                }
            }

            GeminiResult(rawAnswer)
        } catch (_: Exception) {
            GeminiResult(null)
        } finally {
            conn?.disconnect()
        }
    }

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
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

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
        } catch (_: Exception) {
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
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun stripQuestionFillers(raw: String): String {
        return raw.replace(
            Regex("(?i)\\b(what is|who is|tell me about|explain|define|kya hai|kaun hai|kaun tha|kya hota hai|ke bare mein batao|batao|bataiye|please)\\b"),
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

    private fun shortenForBubble(text: String): String {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        val sentences = clean.split(Regex("(?<=[.!?।])\\s+"))
        val combined = sentences.take(2).joinToString(" ")
        return if (combined.length > 230) combined.take(227).trimEnd() + "..." else combined
    }
}
package com.chiku.ai

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

object ChikuBrain {

    const val PREFS_NAME = "chiku_prefs"
    const val KEY_GEMINI_API = "gemini_api_key"
    const val KEY_VOICE_LANG = "voice_language"

    private const val GEMINI_MODEL = "gemini-3.5-flash-lite"
    private const val MAX_HISTORY_PAIRS = 4
    private const val USER_AGENT = "ChikuAI/1.0 (Android Assistant)"
    private const val REBOOT_CONFIRM_WINDOW_MS = 30_000L

    private val historyLock = Any()
    private val conversationHistory = mutableListOf<Pair<String, String>>()
    private val actionTagRegex = Regex("\\[ACTION:([A-Z_]+)(?:\\|([^\\]]*))?\\]")
    private val lightWordRegex = Regex("\\b(flashlight|torch|flash light|light|batti)\\b")

    @Volatile
    private var pendingRebootMode: String? = null

    @Volatile
    private var pendingRebootTime: Long = 0L

    private data class ActionResult(val ok: Boolean, val message: String)
    private data class GeminiResult(val text: String?, val authError: Boolean = false)

    fun clearHistory() {
        synchronized(historyLock) {
            conversationHistory.clear()
        }
    }

    suspend fun processQuery(context: Context, rawInput: String): String = withContext(Dispatchers.IO) {
        val original = rawInput.trim()
        if (original.isEmpty()) {
            return@withContext "Kuch bolo ya type karo Boss, main sun rahi hoon!"
        }

        val cleaned = stripWakeWord(original)
        if (cleaned.isEmpty()) {
            return@withContext "Haan Boss, bolo! Kya help karu?"
        }

        val apiKey = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_API, "")
            ?.trim()
            .orEmpty()

        val normalizedLower = normalizeHindiKeywords(cleaned.lowercase(Locale.getDefault()))

        // 1. Instant offline + Root + Accessibility device commands
        handleDeviceCommand(context, cleaned, normalizedLower, apiKey.isNotEmpty())?.let {
            return@withContext it
        }

        // 2. Quick offline math calculator
        handleMathCommand(normalizedLower)?.let { return@withContext it }

        // 3. Screen reading request (Accessibility, auto-enabled via Root if available)
        val wantsScreenRead = normalizedLower.contains("read screen") ||
            normalizedLower.contains("screen padho") ||
            normalizedLower.contains("screen par kya") ||
            normalizedLower.contains("screen pe kya") ||
            normalizedLower.contains("what is on my screen") ||
            normalizedLower.contains("what's on screen")

        var screenSnapshot: String? = null
        if (wantsScreenRead) {
            val access = ChikuAccessibilityService.instance
            if (access == null) {
                if (ChikuRoot.isRootAvailable()) {
                    ChikuRoot.enableAccessibilityOnly(context)
                    return@withContext "Accessibility auto-ON kar diya Boss! 2 second baad phir poochho."
                }
                return@withContext "Screen padhne ke liye Accessibility ON karo Boss!"
            }
            val text = access.readScreenText()
            if (text.isBlank()) return@withContext "Screen par abhi koi text nahi mila Boss!"
            if (apiKey.isEmpty()) {
                return@withContext shortenForBubble("Screen par yeh likha hai: $text")
            }
            screenSnapshot = text
        }

        // 4. Gemini AI with Hybrid Root + Accessibility Action Execution
        if (apiKey.isNotEmpty()) {
            val geminiResult = askGemini(apiKey, cleaned, screenSnapshot)
            if (geminiResult.text != null) {
                return@withContext processGeminiActions(context, geminiResult.text)
            }
            if (geminiResult.authError) {
                val offline = handleOfflineChat(normalizedLower)
                return@withContext offline ?: "Boss, Gemini API Key invalid ya quota khatam lag raha hai. Settings mein key check kar lo!"
            }
        }

        // 5. Smart offline conversational replies
        handleOfflineChat(normalizedLower)?.let { return@withContext it }

        // 6. Zero-key web knowledge lookup (DuckDuckGo + Wikipedia)
        askDuckDuckGo(cleaned)?.let { return@withContext it }
        askWikipedia(cleaned, looksHindi(original))?.let { return@withContext it }

        return@withContext "Boss, abhi iska jawab nahi mila! Internet ON rakho ya Gemini Key save kar do—phir main phone control aur smart answers dono karungi."
    }

    private fun stripWakeWord(text: String): String {
        val wakeRegex = Regex(
            pattern = "^(hey|ok|okay|hi|hello|sun|suno|are|oye|हे|सुनो|अरे)?\\s*(chiku|चीकू|चिकू)[,!.\\s]*",
            option = RegexOption.IGNORE_CASE
        )
        return text.replace(wakeRegex, "").trim()
    }

    private fun looksHindi(text: String): Boolean = text.any { it in '\u0900'..'\u097F' }

    private fun normalizeHindiKeywords(input: String): String {
        var s = input
        val replacements = listOf(
            "मोबाइल डेटा" to "mobile data",
            "एयरप्लेन मोड" to "airplane mode",
            "फ्लाइट मोड" to "airplane mode",
            "डेटा" to "mobile data",
            "फ्लैश लाइट" to "flashlight",
            "फ्लैशलाइट" to "flashlight",
            "बंद कर दो" to "band karo",
            "बंद कर दे" to "band kar de",
            "बंद करो" to "band karo",
            "बंद" to "band",
            "चालू कर दो" to "on",
            "चालू करो" to "on",
            "चालू" to "on",
            "खोल दो" to "khol do",
            "खोल दे" to "khol de",
            "खोलो" to "kholo",
            "ओपन करो" to "open karo",
            "ओपन" to "open",
            "बढ़ा दो" to "up",
            "बढ़ाओ" to "up",
            "कम कर दो" to "down",
            "कम करो" to "down",
            "स्क्रीन लॉक" to "lock screen",
            "लॉक स्क्रीन" to "lock screen",
            "लॉक करो" to "lock screen",
            "स्प्लिट स्क्रीन" to "split screen",
            "स्क्रॉल डाउन" to "scroll down",
            "नीचे स्क्रॉल" to "scroll down",
            "ऊपर स्क्रॉल" to "scroll up",
            "स्क्रीन पढ़ो" to "read screen",
            "होम स्क्रीन" to "home screen",
            "यूट्यूब" to "youtube",
            "व्हाट्सऐप" to "whatsapp",
            "व्हाट्सएप" to "whatsapp",
            "इंस्टाग्राम" to "instagram",
            "इंस्टा" to "instagram",
            "फेसबुक" to "facebook",
            "टेलीग्राम" to "telegram",
            "स्पॉटिफाई" to "spotify",
            "कैमरा" to "camera",
            "सेटिंग्स" to "settings",
            "सेटिंग" to "settings",
            "क्रोम" to "chrome",
            "गूगल" to "google",
            "मैप्स" to "maps",
            "मैप" to "maps",
            "गैलरी" to "gallery",
            "कैलकुलेटर" to "calculator",
            "टॉर्च" to "torch",
            "लाइट" to "light",
            "बत्ती" to "light",
            "जलाओ" to "on",
            "जला" to "on",
            "ऑन" to "on",
            "बुझाओ" to "off",
            "ऑफ" to "off",
            "आवाज़" to "volume",
            "आवाज" to "volume",
            "वॉल्यूम" to "volume",
            "तेज़" to "up",
            "तेज" to "up",
            "धीमी" to "down",
            "फुल" to "full",
            "मीडियम" to "medium",
            "म्यूट" to "mute",
            "साइलेंट" to "mute",
            "होम" to "home",
            "वापस" to "back",
            "पीछे" to "back",
            "बैक" to "back",
            "रीसेंट" to "recents",
            "नोटिफिकेशन" to "notifications",
            "स्क्रीनशॉट" to "screenshot",
            "रीस्टार्ट" to "reboot",
            "रीबूट" to "reboot",
            "रिकवरी" to "recovery",
            "टाइम" to "time",
            "समय" to "time",
            "तारीख" to "date",
            "डेट" to "date",
            "बैटरी" to "battery",
            "चार्जिंग" to "charging",
            "वाई-फाई" to "wifi",
            "वाईफाई" to "wifi",
            "ब्लूटूथ" to "bluetooth",
            "ब्राइटनेस" to "brightness",
            "रोशनी" to "brightness",
            "प्रतिशत" to "%",
            "परसेंट" to "%",
            "कॉल करो" to "call"
        )
        for ((hi, en) in replacements) {
            s = s.replace(hi, en)
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun handleDeviceCommand(
        context: Context,
        raw: String,
        lower: String,
        hasApiKey: Boolean
    ): String? {
        // 0. Pending reboot confirmation (prevents accidental restarts from voice noise)
        val pendingMode = pendingRebootMode
        if (pendingMode != null && System.currentTimeMillis() - pendingRebootTime <= REBOOT_CONFIRM_WINDOW_MS) {
            if (lower.contains("cancel") || lower.contains("mat karo") || lower.contains("rehne do") ||
                lower == "no" || lower == "nahi"
            ) {
                pendingRebootMode = null
                return "Reboot cancel kar diya Boss!"
            }
            if (lower.contains("confirm") || lower.contains("haan reboot") || lower.contains("yes reboot") ||
                lower.contains("haan restart") || lower.contains("yes restart")
            ) {
                pendingRebootMode = null
                val res = ChikuRoot.rebootDevice(pendingMode)
                return if (res.ok) "Phone reboot ho raha hai Boss!" else "Reboot ke liye Root access chahiye Boss!"
            }
        } else if (pendingMode != null) {
            pendingRebootMode = null
        }

        // 1. Root 1-tap Auto-Setup command (FIXED: .output instead of .message)
        if (lower.contains("root setup") || lower.contains("auto setup") ||
            lower.contains("permissions on") || lower.contains("accessibility on")
        ) {
            return ChikuRoot.autoGrantAllAndEnableAccessibility(context).output
        }

        // 2. Airplane / Flight Mode (checked BEFORE flashlight so "flight" never triggers "light")
        if (lower.contains("airplane") || lower.contains("flight mode") || lower.contains("aeroplane")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable")
            if (turnOn && !turnOff) return setAirplaneModeHybrid(context, true).message
            if (turnOff) return setAirplaneModeHybrid(context, false).message
            return launchIntentSafe(
                context,
                Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
                "Airplane mode settings khol di Boss!"
            ).message
        }

        // 3. Flashlight / Torch (word-boundary regex avoids matching words like "flight" or "highlight")
        if (lightWordRegex.containsMatchIn(lower)) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("jala") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("bujha") || lower.contains("stop")
            if (turnOn && !turnOff) return toggleFlashlight(context, true).message
            if (turnOff) return toggleFlashlight(context, false).message
        }

        // 4. Wi-Fi ON/OFF (Root direct toggle)
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setWifiHybrid(context, true).message
            if (turnOff) return setWifiHybrid(context, false).message
            return openWifiPanel(context).message
        }

        // 5. Mobile Data ON/OFF (Root direct toggle)
        if (lower.contains("mobile data") || lower.contains("cellular data") ||
            Regex("\\bdata\\b").containsMatchIn(lower) || Regex("\\binternet\\b").containsMatchIn(lower)
        ) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setMobileDataHybrid(context, true).message
            if (turnOff) return setMobileDataHybrid(context, false).message
        }

        // 6. Bluetooth ON/OFF (Root direct toggle)
        if (lower.contains("bluetooth")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setBluetoothHybrid(context, true).message
            if (turnOff) return setBluetoothHybrid(context, false).message
            return launchIntentSafe(
                context,
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "Bluetooth settings khol di Boss!"
            ).message
        }

        // 7. Brightness exact % / up / down (Root direct control)
        if (lower.contains("brightness") || lower.contains("roshni") || lower.contains("chamak")) {
            val pctMatch = Regex("(\\d{1,3})\\s*%?").find(lower)
            return when {
                pctMatch != null -> setBrightnessHybrid(context, pctMatch.groupValues[1].toInt()).message
                lower.contains("full") || lower.contains("max") -> setBrightnessHybrid(context, 100).message
                lower.contains("low") || lower.contains("min") || lower.contains("dim") -> setBrightnessHybrid(context, 15).message
                lower.contains("medium") || lower.contains("half") || lower.contains("aadhi") -> setBrightnessHybrid(context, 50).message
                lower.contains("up") || lower.contains("badha") || lower.contains("tez") || lower.contains("high") ->
                    adjustBrightnessHybrid(context, +20).message
                lower.contains("down") || lower.contains("kam") ->
                    adjustBrightnessHybrid(context, -20).message
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display/Brightness settings khol di Boss!"
                ).message
            }
        }

        // 8. Volume controls
        if (lower.contains("volume") || lower.contains("awaz") || lower.contains("aawaz") || lower.contains("sound")) {
            return when {
                lower.contains("max") || lower.contains("full") -> controlVolume(context, "max").message
                lower.contains("up") || lower.contains("badha") || lower.contains("tez") || lower.contains("high") ->
                    controlVolume(context, "up").message
                lower.contains("down") || lower.contains("kam") || lower.contains("low") || lower.contains("dhim") ->
                    controlVolume(context, "down").message
                lower.contains("mute") || lower.contains("silent") || lower.contains("band") ->
                    controlVolume(context, "mute").message
                else -> null
            }
        }

        // 9. Hybrid Navigation & Global Controls (Accessibility + Root backup)
        if (lower == "go home" || lower == "home" || lower == "home screen" || lower.contains("home jao")) {
            return performHybridNav("Home screen", { it.performHome() }, { ChikuRoot.keyEvent(3).ok }).message
        }
        if (lower == "go back" || lower == "back" || lower == "wapas" || lower.contains("piche jao") || lower.contains("back jao")) {
            return performHybridNav("Back", { it.performBack() }, { ChikuRoot.keyEvent(4).ok }).message
        }
        if (lower.contains("recent app") || lower == "recents" || lower.contains("background app")) {
            return performHybridNav("Recent apps", { it.performRecents() }, { ChikuRoot.keyEvent(187).ok }).message
        }
        if (lower.contains("open notification") || lower.contains("notification kholo") ||
            lower == "notifications" || lower == "notification"
        ) {
            return performHybridNav("Notifications", { it.performNotifications() }, { ChikuRoot.expandNotifications().ok }).message
        }
        if (lower.contains("quick settings") || lower.contains("control center")) {
            return performHybridNav("Quick Settings", { it.performQuickSettings() }, { ChikuRoot.expandQuickSettings().ok }).message
        }
        if (lower.contains("screenshot") || lower.contains("screen shot")) {
            return takeScreenshotHybrid(context).message
        }
        if (lower.contains("lock screen") || lower.contains("phone lock") || lower == "lock") {
            return lockScreenHybrid().message
        }
        if (lower.contains("split screen")) {
            return performHybridNav("Split screen", { it.performSplitScreen() }, { false }).message
        }
        if (lower.contains("power menu")) {
            return performHybridNav("Power menu", { it.performPowerDialog() }, { false }).message
        }
        if (lower.contains("scroll down") || lower.contains("niche scroll") || lower.contains("neeche scroll")) {
            return scrollHybrid(context, true).message
        }
        if (lower.contains("scroll up") || lower.contains("upar scroll")) {
            return scrollHybrid(context, false).message
        }

        // 10. Reboot / Recovery (safe 2-step confirmation)
        if (lower.contains("reboot") || lower.contains("restart phone") || lower.contains("phone restart")) {
            if (!ChikuRoot.isRootAvailable()) {
                return "Reboot ke liye Magisk/KernelSU mein Chiku AI ko Root allow karo Boss!"
            }
            val mode = if (lower.contains("recovery")) "recovery" else "normal"
            pendingRebootMode = mode
            pendingRebootTime = System.currentTimeMillis()
            val label = if (mode == "recovery") "Recovery mode mein reboot" else "Phone reboot"
            return "$label karne ke liye 30 second mein 'confirm reboot' bolo ya likho Boss!"
        }

        // 11. Time, Date & Battery
        if (lower.contains("time") || lower.contains("samay") || lower.contains("kitne baje") || lower.contains("baja hai")) {
            val time = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return "Abhi $time ho rahe hain Boss!"
        }
        if (lower.contains("date") || lower.contains("tarikh") || lower.contains("taareekh") || lower.contains("aaj kya din")) {
            val date = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date())
            return "Aaj $date hai Boss!"
        }
        if (lower.contains("battery") || lower.contains("charging") || lower.contains("charge kitna")) {
            return getBatteryInfo(context)
        }

        // 12. Dial Phone Number
        val dialRegex = Regex("(?:call|dial|phone lagao|call karo)\\s+([+]?[0-9][0-9\\s-]{4,})")
        dialRegex.find(lower)?.let { match ->
            return dialNumber(context, match.groupValues[1]).message
        }

        // 13. YouTube & Google search
        extractYouTubeQuery(raw)?.let { return openYouTubeSearch(context, it).message }
        extractGoogleQuery(raw)?.let { return openGoogleSearch(context, it).message }

        // 14. Close / Force-Stop App (Root power!)
        extractCloseAppName(lower)?.let { target ->
            val closeResult = closeAppByName(context, target)
            if (closeResult != null) return closeResult
            if (!hasApiKey) return "'$target' app phone mein nahi mila Boss!"
        }

        // 15. Direct Open App (falls back to Gemini when natural phrasing/typo isn't matched locally)
        extractAppName(lower)?.let { target ->
            val direct = tryOpenAppDirect(context, target)
            if (direct != null) return direct
            if (!hasApiKey) return "'$target' app phone mein nahi mila Boss!"
        }

        return null
    }

    private suspend fun processGeminiActions(context: Context, rawGeminiReply: String): String {
        val matches = actionTagRegex.findAll(rawGeminiReply).toList()
        val spokenText = rawGeminiReply.replace(actionTagRegex, "").replace(Regex("\\s+"), " ").trim()

        if (matches.isEmpty()) {
            return spokenText.ifEmpty { "Haan Boss, bolo!" }
        }

        var lastResult: ActionResult? = null
        var firstError: String? = null
        var previousWasAppOpen = false

        for (match in matches) {
            val type = match.groupValues[1].trim()
            val param = match.groupValues[2].trim()

            if (previousWasAppOpen) {
                delay(1500L)
            } else if (lastResult != null) {
                delay(650L)
            }

            val res = executeAction(context, type, param)
            lastResult = res
            if (!res.ok && firstError == null) {
                firstError = res.message
            }
            previousWasAppOpen = (type == "OPEN_APP" || type == "YOUTUBE_SEARCH" || type == "GOOGLE_SEARCH")
        }

        return when {
            firstError != null -> firstError
            spokenText.isNotEmpty() -> spokenText
            lastResult != null -> lastResult.message
            else -> "Done Boss!"
        }
    }

    private fun executeAction(context: Context, type: String, param: String): ActionResult {
        val pLower = param.lowercase(Locale.getDefault()).trim()
        return when (type) {
            "OPEN_APP" -> openAppByName(context, normalizeHindiKeywords(pLower))
            "CLOSE_APP" -> {
                val msg = closeAppByName(context, normalizeHindiKeywords(pLower))
                if (msg != null) ActionResult(!msg.contains("Root") && !msg.contains("safe nahi") && !msg.contains("fail") && !msg.contains("band nahi"), msg)
                else ActionResult(false, "'$param' app phone mein nahi mila Boss!")
            }
            "YOUTUBE_SEARCH" -> openYouTubeSearch(context, param)
            "GOOGLE_SEARCH" -> openGoogleSearch(context, param)
            "DIAL" -> dialNumber(context, param)
            "TORCH" -> toggleFlashlight(context, pLower == "on" || pLower == "true")
            "WIFI" -> when (pLower) {
                "on", "true", "enable" -> setWifiHybrid(context, true)
                "off", "false", "disable" -> setWifiHybrid(context, false)
                else -> openWifiPanel(context)
            }
            "DATA" -> setMobileDataHybrid(context, pLower != "off" && pLower != "false" && pLower != "disable")
            "BLUETOOTH" -> when (pLower) {
                "on", "true", "enable" -> setBluetoothHybrid(context, true)
                "off", "false", "disable" -> setBluetoothHybrid(context, false)
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                )
            }
            "AIRPLANE" -> when (pLower) {
                "on", "true", "enable" -> setAirplaneModeHybrid(context, true)
                "off", "false", "disable" -> setAirplaneModeHybrid(context, false)
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
                    "Airplane mode settings khol di Boss!"
                )
            }
            "BRIGHTNESS" -> {
                val num = Regex("(\\d{1,3})").find(pLower)?.groupValues?.get(1)?.toIntOrNull()
                when {
                    num != null -> setBrightnessHybrid(context, num)
                    pLower == "up" -> adjustBrightnessHybrid(context, +20)
                    pLower == "down" -> adjustBrightnessHybrid(context, -20)
                    pLower == "max" || pLower == "full" -> setBrightnessHybrid(context, 100)
                    pLower == "min" || pLower == "low" -> setBrightnessHybrid(context, 15)
                    else -> launchIntentSafe(
                        context,
                        Intent(Settings.ACTION_DISPLAY_SETTINGS),
                        "Display settings khol di Boss!"
                    )
                }
            }
            "VOLUME" -> controlVolume(context, pLower)
            "HOME" -> performHybridNav("Home screen", { it.performHome() }, { ChikuRoot.keyEvent(3).ok })
            "BACK" -> performHybridNav("Back", { it.performBack() }, { ChikuRoot.keyEvent(4).ok })
            "RECENTS" -> performHybridNav("Recent apps", { it.performRecents() }, { ChikuRoot.keyEvent(187).ok })
            "NOTIFICATIONS" -> performHybridNav("Notifications", { it.performNotifications() }, { ChikuRoot.expandNotifications().ok })
            "QUICK_SETTINGS" -> performHybridNav("Quick Settings", { it.performQuickSettings() }, { ChikuRoot.expandQuickSettings().ok })
            "SCREENSHOT" -> takeScreenshotHybrid(context)
            "LOCK_SCREEN" -> lockScreenHybrid()
            "POWER_MENU" -> performHybridNav("Power menu", { it.performPowerDialog() }, { false })
            "SPLIT_SCREEN" -> performHybridNav("Split screen", { it.performSplitScreen() }, { false })
            "SCROLL" -> scrollHybrid(context, !pLower.equals("up", true))
            "CLICK_TEXT" -> performClickText(context, param)
            "TYPE_TEXT" -> performTypeText(context, param)
            "SETTINGS" -> launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!")
            "AUTO_SETUP" -> {
                val res = ChikuRoot.autoGrantAllAndEnableAccessibility(context)
                ActionResult(res.ok, res.output)
            }
            else -> ActionResult(false, "Ye action abhi supported nahi hai Boss.")
        }
    }

    // ---------- HYBRID ROOT + ACCESSIBILITY HELPERS ----------

    private fun performHybridNav(
        label: String,
        accessibilityBlock: (ChikuAccessibilityService) -> Boolean,
        rootBlock: () -> Boolean
    ): ActionResult {
        val access = ChikuAccessibilityService.instance
        if (access != null && accessibilityBlock(access)) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        if (ChikuRoot.isRootAvailable() && rootBlock()) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        return ActionResult(false, "$label ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun scrollHybrid(context: Context, forward: Boolean): ActionResult {
        val label = if (forward) "Scroll down" else "Scroll up"
        val access = ChikuAccessibilityService.instance
        if (access != null && access.scrollScreen(forward)) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        if (ChikuRoot.isRootAvailable()) {
            val metrics = context.resources.displayMetrics
            val cx = (metrics.widthPixels * 0.5f).toInt()
            val startY = (metrics.heightPixels * if (forward) 0.72f else 0.30f).toInt()
            val endY = (metrics.heightPixels * if (forward) 0.28f else 0.72f).toInt()
            if (ChikuRoot.swipe(cx, startY, cx, endY, 320).ok) {
                return ActionResult(true, "$label kar diya Boss!")
            }
        }
        return ActionResult(false, "Scroll ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun takeScreenshotHybrid(context: Context): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.takeScreenshot(context)
            if (res.ok) return ActionResult(true, res.output)
        }
        val access = ChikuAccessibilityService.instance
        if (access != null && access.performScreenshot()) {
            return ActionResult(true, "Screenshot le liya Boss!")
        }
        return ActionResult(false, "Screenshot ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun lockScreenHybrid(): ActionResult {
        if (ChikuRoot.isRootAvailable() && ChikuRoot.lockScreen().ok) {
            return ActionResult(true, "Screen lock kar di Boss!")
        }
        val access = ChikuAccessibilityService.instance
        if (access != null && access.performLockScreen()) {
            return ActionResult(true, "Screen lock kar di Boss!")
        }
        return ActionResult(false, "Screen lock ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun setWifiHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setWifi(enable)
            if (res.ok) return ActionResult(true, if (enable) "Wi-Fi ON kar diya Boss!" else "Wi-Fi OFF kar diya Boss!")
        }
        return openWifiPanel(context)
    }

    private fun setMobileDataHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setMobileData(enable)
            if (res.ok) return ActionResult(true, if (enable) "Mobile Data ON kar diya Boss!" else "Mobile Data OFF kar diya Boss!")
        }
        val fallbackIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
        }
        return launchIntentSafe(
            context,
            fallbackIntent,
            "Direct data toggle ke liye Root chahiye — Internet panel khol diya Boss!"
        )
    }

    private fun setBluetoothHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setBluetooth(enable)
            if (res.ok) return ActionResult(true, if (enable) "Bluetooth ON kar diya Boss!" else "Bluetooth OFF kar diya Boss!")
        }
        return launchIntentSafe(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS), "Bluetooth settings khol di Boss!")
    }

    private fun setAirplaneModeHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setAirplaneMode(enable)
            if (res.ok) return ActionResult(true, if (enable) "Airplane Mode ON kar diya Boss!" else "Airplane Mode OFF kar diya Boss!")
        }
        return launchIntentSafe(
            context,
            Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
            "Airplane mode settings khol di Boss!"
        )
    }

    private fun setBrightnessHybrid(context: Context, percent: Int): ActionResult {
        val safePct = percent.coerceIn(1, 100)
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setBrightnessPercent(safePct)
            if (res.ok) return ActionResult(true, "Brightness $safePct% kar di Boss!")
        }
        return launchIntentSafe(
            context,
            Intent(Settings.ACTION_DISPLAY_SETTINGS),
            "Brightness ke liye Root chahiye — Display settings khol di Boss!"
        )
    }

    private fun adjustBrightnessHybrid(context: Context, deltaPct: Int): ActionResult {
        val currentRaw = try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        } catch (_: Exception) {
            128
        }
        val currentPct = (currentRaw * 100 / 255).coerceIn(5, 100)
        return setBrightnessHybrid(context, (currentPct + deltaPct).coerceIn(5, 100))
    }

    private fun performClickText(context: Context, target: String): ActionResult {
        val service = ChikuAccessibilityService.instance
        if (service == null) {
            if (ChikuRoot.isRootAvailable()) {
                ChikuRoot.enableAccessibilityOnly(context)
                return ActionResult(false, "Accessibility auto-ON kar diya Boss! 2 second baad phir try karo.")
            }
            return ActionResult(false, "Button click ke liye Accessibility ON karo Boss!")
        }
        return if (service.clickTextOnScreen(target)) {
            ActionResult(true, "'$target' par click kar diya Boss!")
        } else {
            ActionResult(false, "Screen par '$target' button nahi mila Boss.")
        }
    }

    private fun performTypeText(context: Context, text: String): ActionResult {
        val service = ChikuAccessibilityService.instance
        if (service == null) {
            if (ChikuRoot.isRootAvailable()) {
                ChikuRoot.enableAccessibilityOnly(context)
                return ActionResult(false, "Accessibility auto-ON kar diya Boss! 2 second baad phir try karo.")
            }
            return ActionResult(false, "Type karne ke liye Accessibility ON karo Boss!")
        }
        return if (service.typeTextOnScreen(text)) {
            ActionResult(true, "'$text' type kar diya Boss!")
        } else {
            ActionResult(false, "Screen par koi active text box nahi mila Boss.")
        }
    }

    private fun toggleFlashlight(context: Context, enable: Boolean): ActionResult {
        return try {
            val camManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var backFlashId: String? = null
            var anyFlashId: String? = null
            for (id in camManager.cameraIdList) {
                val chars = camManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    if (anyFlashId == null) anyFlashId = id
                    if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                        backFlashId = id
                        break
                    }
                }
            }
            val camId = backFlashId ?: anyFlashId
            if (camId != null) {
                camManager.setTorchMode(camId, enable)
                ActionResult(true, if (enable) "Flashlight ON kar di Boss!" else "Flashlight OFF kar di Boss!")
            } else {
                ActionResult(false, "Is phone mein flashlight nahi mili Boss.")
            }
        } catch (_: Exception) {
            ActionResult(false, "Flashlight control nahi ho paya Boss.")
        }
    }

    private fun controlVolume(context: Context, mode: String): ActionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return try {
            when (mode) {
                "max", "full" -> {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Media volume full kar diya Boss!")
                }
                "up" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Volume badha diya Boss!")
                }
                "down" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Volume kam kar diya Boss!")
                }
                "mute", "silent" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Media mute kar diya Boss!")
                }
                else -> ActionResult(false, "Volume command samajh nahi aaya Boss.")
            }
        } catch (_: Exception) {
            ActionResult(false, "Volume change blocked hai (Do Not Disturb check karo Boss).")
        }
    }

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
        } catch (_: Exception) {
            "Battery check karne mein error aaya."
        }
    }

    private fun dialNumber(context: Context, rawDigits: String): ActionResult {
        val digits = rawDigits.replace(Regex("[^+0-9]"), "")
        if (digits.length < 3) return ActionResult(false, "Valid phone number bolo Boss!")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")),
            "$digits dialer mein daal diya Boss!"
        )
    }

    private fun openYouTubeSearch(context: Context, query: String): ActionResult {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")),
            "YouTube par '$query' search kar diya Boss!"
        )
    }

    private fun openGoogleSearch(context: Context, query: String): ActionResult {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")),
            "Google par '$query' khol diya Boss!"
        )
    }

    private fun openWifiPanel(context: Context): ActionResult {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        return launchIntentSafe(context, intent, "Wi-Fi / Internet panel khol diya Boss!")
    }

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

    private fun stripNaturalFillers(raw: String): String {
        return raw.replace(
            Regex("\\b(bhai|yaar|zara|please|plz|ek kaam karo|mere liye|app|the|mera|meri)\\b"),
            " "
        ).replace(Regex("\\s+"), " ").trim()
    }

    private fun extractCloseAppName(lower: String): String? {
        val patterns = listOf(
            Regex("^(?:close|kill|stop|force stop)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:band karo|band kar do|band kar de|band kar|close karo|close kar do|kill karo|kill kar do|stop karo)$")
        )
        val blocked = setOf(
            "light", "torch", "flashlight", "batti", "wifi", "wi-fi", "data", "mobile data",
            "net", "internet", "bluetooth", "airplane", "airplane mode", "flight mode",
            "volume", "awaz", "aawaz", "sound", "screen", "phone", "mobile", "chiku"
        )
        for (p in patterns) {
            p.find(lower)?.let { match ->
                val candidate = stripNaturalFillers(match.groupValues[1])
                if (candidate.isNotEmpty() && candidate !in blocked) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun extractAppName(lower: String): String? {
        val patterns = listOf(
            Regex("^(?:open|launch|start)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:kholo|khol do|khol de|open karo|open kar do|chalu karo|start karo)$")
        )
        val blocked = setOf(
            "light", "torch", "flashlight", "wifi", "wi-fi", "data", "mobile data",
            "bluetooth", "airplane mode", "notifications", "notification", "quick settings"
        )
        for (p in patterns) {
            p.find(lower)?.let { match ->
                val candidate = stripNaturalFillers(match.groupValues[1])
                if (candidate.isNotEmpty() && candidate !in blocked && !candidate.contains("khol kar")) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun resolvePackageByName(context: Context, nameInput: String): Pair<String, String>? {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return null
        val pm = context.packageManager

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
            "calculator" to "com.google.android.calculator",
            "paytm" to "net.one97.paytm",
            "phonepe" to "com.phonepe.app",
            "gpay" to "com.google.android.apps.nbu.paisa.user"
        )

        aliases[name]?.let { pkg ->
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                return pkg to name.replaceFirstChar { it.uppercase() }
            }
        }

        return try {
            val mainIntent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
            val apps = pm.queryIntentActivities(mainIntent, 0)
            val matched = apps.firstOrNull { resolveInfo ->
                val label = resolveInfo.loadLabel(pm).toString().lowercase(Locale.getDefault())
                label == name || label.contains(name)
            }
            if (matched != null) {
                matched.activityInfo.packageName to matched.loadLabel(pm).toString()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun tryOpenAppDirect(context: Context, nameInput: String): String? {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return null

        when {
            name.contains("wifi") || name.contains("wi-fi") || name.contains("internet") ->
                return openWifiPanel(context).message
            name.contains("bluetooth") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                ).message
            name.contains("brightness") || name.contains("display") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display settings khol di Boss!"
                ).message
            name.contains("setting") ->
                return launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!").message
            name.contains("camera") ->
                return launchIntentSafe(
                    context,
                    Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                    "Camera khol diya Boss!"
                ).message
        }

        val resolved = resolvePackageByName(context, name) ?: return null
        val (pkg, label) = resolved
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return "$label start nahi ho paya Boss."
        return launchIntentSafe(context, launch, "$label khol diya Boss!").message
    }

    private fun openAppByName(context: Context, nameInput: String): ActionResult {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return ActionResult(false, "App ka naam bolo Boss!")

        when {
            name.contains("wifi") || name.contains("wi-fi") || name.contains("internet") ->
                return openWifiPanel(context)
            name.contains("bluetooth") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                )
            name.contains("brightness") || name.contains("display") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display settings khol di Boss!"
                )
            name.contains("setting") ->
                return launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!")
            name.contains("camera") ->
                return launchIntentSafe(
                    context,
                    Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                    "Camera khol diya Boss!"
                )
        }

        val resolved = resolvePackageByName(context, name)
            ?: return ActionResult(false, "'$name' app phone mein nahi mila Boss!")
        val (pkg, label) = resolved
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return ActionResult(false, "$label start nahi ho paya Boss.")
        return launchIntentSafe(context, launch, "$label khol diya Boss!")
    }

    private fun closeAppByName(context: Context, nameInput: String): String? {
        val resolved = resolvePackageByName(context, nameInput) ?: return null
        if (!ChikuRoot.isRootAvailable()) {
            return "App force-stop karne ke liye Root access allow karo Boss!"
        }
        val (pkg, label) = resolved
        val res = ChikuRoot.forceStopPackage(pkg)
        return if (res.ok) {
            "$label band kar diya Boss!"
        } else {
            res.output.ifBlank { "$label band nahi ho paya Boss." }
        }
    }

    private fun launchIntentSafe(context: Context, intent: Intent, successMsg: String): ActionResult {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            ActionResult(true, successMsg)
        } catch (_: Exception) {
            val access = ChikuAccessibilityService.instance
            if (access != null) {
                try {
                    access.startActivity(intent)
                    return ActionResult(true, successMsg)
                } catch (_: Exception) {
                }
            }
            ActionResult(false, "App open blocked hua Boss. Overlay permission check kar lo!")
        }
    }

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
            lower.contains("joke") || lower.contains("chutkula") || lower.contains("hasa") -> jokes.random()
            lower.contains("motivat") || lower.contains("quote") || lower.contains("suvichar") -> quotes.random()
            lower.contains("thank") || lower.contains("shukriya") || lower.contains("dhanyawad") -> "Welcome Boss! Hamesha ready hoon."
            lower.contains("love you") || lower.contains("pyaar") -> "Aww, main bhi hamesha tumhare saath hoon Boss!"
            lower.contains("bye") || lower.contains("alvida") -> "Bye Boss! Jab zaroorat ho bas mujhe bula lena."
            lower.contains("help") || lower.contains("kya kar sakti") || lower.contains("commands") ->
                "Main apps open/close, Wi-Fi, Data, Bluetooth, Airplane mode, Brightness %, Torch, Volume, Back/Home/Scroll, Screenshot, Lock, Screen Click/Type, aur AI answers de sakti hoon!"
            else -> null
        }
    }

    private fun askGemini(apiKey: String, prompt: String, screenContext: String?): GeminiResult {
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

            val userPrompt = if (!screenContext.isNullOrBlank()) {
                "User asked: \"$prompt\"\n\nCurrent screen text: $screenContext"
            } else {
                prompt
            }
            contentsArray.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            })

            val systemPrompt = "You are Chiku, a smart, cute Android floating AI assistant with Hybrid Root + Accessibility phone control. " +
                "Reply briefly (1-2 short sentences) in the user's language (natural Hinglish if user speaks Hinglish/Hindi). " +
                "No markdown (*, #, bullets) because replies are spoken aloud.\n" +
                "When the user wants a phone action, prefix your reply with exact tags:\n" +
                "[ACTION:OPEN_APP|app name]\n" +
                "[ACTION:CLOSE_APP|app name]\n" +
                "[ACTION:YOUTUBE_SEARCH|query]\n" +
                "[ACTION:GOOGLE_SEARCH|query]\n" +
                "[ACTION:DIAL|phone digits]\n" +
                "[ACTION:TORCH|on] or [ACTION:TORCH|off]\n" +
                "[ACTION:WIFI|on] or [ACTION:WIFI|off]\n" +
                "[ACTION:DATA|on] or [ACTION:DATA|off]\n" +
                "[ACTION:BLUETOOTH|on] or [ACTION:BLUETOOTH|off]\n" +
                "[ACTION:AIRPLANE|on] or [ACTION:AIRPLANE|off]\n" +
                "[ACTION:BRIGHTNESS|1-100 or up/down/max/min]\n" +
                "[ACTION:VOLUME|up/down/max/mute]\n" +
                "[ACTION:HOME], [ACTION:BACK], [ACTION:RECENTS], [ACTION:NOTIFICATIONS], [ACTION:QUICK_SETTINGS]\n" +
                "[ACTION:SCREENSHOT], [ACTION:LOCK_SCREEN], [ACTION:SPLIT_SCREEN], [ACTION:POWER_MENU]\n" +
                "[ACTION:SCROLL|down] or [ACTION:SCROLL|up]\n" +
                "[ACTION:CLICK_TEXT|visible button label]\n" +
                "[ACTION:TYPE_TEXT|text to type]\n" +
                "[ACTION:SETTINGS], [ACTION:AUTO_SETUP]\n" +
                "Never reboot automatically; if user asks to reboot/restart, ask them to say 'confirm reboot'.\n" +
                "For normal chat or knowledge questions, do NOT output any [ACTION:...] tag."

            val body = JSONObject().apply {
                put("system_instruction", JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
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

            if (code == 400 || code == 401 || code == 403) return GeminiResult(null, authError = true)
            if (code !in 200..299 || responseText.isEmpty()) return GeminiResult(null)

            val json = JSONObject(responseText)
            val candidates = json.optJSONArray("candidates") ?: return GeminiResult(null)
            if (candidates.length() == 0) return GeminiResult(null)
            val parts = candidates.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return GeminiResult(null)

            var rawAnswer: String? = null
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val txt = part.optString("text", "").trim()
                if (txt.isNotEmpty()) {
                    rawAnswer = cleanMarkdown(txt)
                    break
                }
            }

            if (rawAnswer != null) {
                val historyReply = rawAnswer.replace(actionTagRegex, "").replace(Regex("\\s+"), " ").trim()
                if (historyReply.isNotEmpty()) {
                    synchronized(historyLock) {
                        conversationHistory.add("user" to prompt)
                        conversationHistory.add("model" to historyReply)
                        while (conversationHistory.size > MAX_HISTORY_PAIRS * 2) {
                            conversationHistory.removeAt(0)
                        }
                    }
                }
            }

            GeminiResult(rawAnswer)
        } catch (_: Exception) {
            GeminiResult(null)
        } finally {
            conn?.disconnect()
        }
    }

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
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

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
        } catch (_: Exception) {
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
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun stripQuestionFillers(raw: String): String {
        return raw.replace(
            Regex("(?i)\\b(what is|who is|tell me about|explain|define|kya hai|kaun hai|kaun tha|kya hota hai|ke bare mein batao|batao|bataiye|please)\\b"),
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

    private fun shortenForBubble(text: String): String {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        val sentences = clean.split(Regex("(?<=[.!?।])\\s+"))
        val combined = sentences.take(2).joinToString(" ")
        return if (combined.length > 230) combined.take(227).trimEnd() + "..." else combined
    }
}
package com.chiku.ai

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

object ChikuBrain {

    const val PREFS_NAME = "chiku_prefs"
    const val KEY_GEMINI_API = "gemini_api_key"
    const val KEY_VOICE_LANG = "voice_language"

    private const val GEMINI_MODEL = "gemini-3.5-flash-lite"
    private const val MAX_HISTORY_PAIRS = 4
    private const val USER_AGENT = "ChikuAI/1.0 (Android Assistant)"
    private const val REBOOT_CONFIRM_WINDOW_MS = 30_000L

    private val historyLock = Any()
    private val conversationHistory = mutableListOf<Pair<String, String>>()
    private val actionTagRegex = Regex("\\[ACTION:([A-Z_]+)(?:\\|([^\\]]*))?\\]")
    private val lightWordRegex = Regex("\\b(flashlight|torch|flash light|light|batti)\\b")

    @Volatile
    private var pendingRebootMode: String? = null

    @Volatile
    private var pendingRebootTime: Long = 0L

    private data class ActionResult(val ok: Boolean, val message: String)
    private data class GeminiResult(val text: String?, val authError: Boolean = false)

    fun clearHistory() {
        synchronized(historyLock) {
            conversationHistory.clear()
        }
    }

    suspend fun processQuery(context: Context, rawInput: String): String = withContext(Dispatchers.IO) {
        val original = rawInput.trim()
        if (original.isEmpty()) {
            return@withContext "Kuch bolo ya type karo Boss, main sun rahi hoon!"
        }

        val cleaned = stripWakeWord(original)
        if (cleaned.isEmpty()) {
            return@withContext "Haan Boss, bolo! Kya help karu?"
        }

        val apiKey = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_API, "")
            ?.trim()
            .orEmpty()

        val normalizedLower = normalizeHindiKeywords(cleaned.lowercase(Locale.getDefault()))

        // 1. Instant offline + Root + Accessibility device commands
        handleDeviceCommand(context, cleaned, normalizedLower, apiKey.isNotEmpty())?.let {
            return@withContext it
        }

        // 2. Quick offline math calculator
        handleMathCommand(normalizedLower)?.let { return@withContext it }

        // 3. Screen reading request (Accessibility, auto-enabled via Root if available)
        val wantsScreenRead = normalizedLower.contains("read screen") ||
            normalizedLower.contains("screen padho") ||
            normalizedLower.contains("screen par kya") ||
            normalizedLower.contains("screen pe kya") ||
            normalizedLower.contains("what is on my screen") ||
            normalizedLower.contains("what's on screen")

        var screenSnapshot: String? = null
        if (wantsScreenRead) {
            val access = ChikuAccessibilityService.instance
            if (access == null) {
                if (ChikuRoot.isRootAvailable()) {
                    ChikuRoot.enableAccessibilityOnly(context)
                    return@withContext "Accessibility auto-ON kar diya Boss! 2 second baad phir poochho."
                }
                return@withContext "Screen padhne ke liye Accessibility ON karo Boss!"
            }
            val text = access.readScreenText()
            if (text.isBlank()) return@withContext "Screen par abhi koi text nahi mila Boss!"
            if (apiKey.isEmpty()) {
                return@withContext shortenForBubble("Screen par yeh likha hai: $text")
            }
            screenSnapshot = text
        }

        // 4. Gemini AI with Hybrid Root + Accessibility Action Execution
        if (apiKey.isNotEmpty()) {
            val geminiResult = askGemini(apiKey, cleaned, screenSnapshot)
            if (geminiResult.text != null) {
                return@withContext processGeminiActions(context, geminiResult.text)
            }
            if (geminiResult.authError) {
                val offline = handleOfflineChat(normalizedLower)
                return@withContext offline ?: "Boss, Gemini API Key invalid ya quota khatam lag raha hai. Settings mein key check kar lo!"
            }
        }

        // 5. Smart offline conversational replies
        handleOfflineChat(normalizedLower)?.let { return@withContext it }

        // 6. Zero-key web knowledge lookup (DuckDuckGo + Wikipedia)
        askDuckDuckGo(cleaned)?.let { return@withContext it }
        askWikipedia(cleaned, looksHindi(original))?.let { return@withContext it }

        return@withContext "Boss, abhi iska jawab nahi mila! Internet ON rakho ya Gemini Key save kar do—phir main phone control aur smart answers dono karungi."
    }

    private fun stripWakeWord(text: String): String {
        val wakeRegex = Regex(
            pattern = "^(hey|ok|okay|hi|hello|sun|suno|are|oye|हे|सुनो|अरे)?\\s*(chiku|चीकू|चिकू)[,!.\\s]*",
            option = RegexOption.IGNORE_CASE
        )
        return text.replace(wakeRegex, "").trim()
    }

    private fun looksHindi(text: String): Boolean = text.any { it in '\u0900'..'\u097F' }

    private fun normalizeHindiKeywords(input: String): String {
        var s = input
        val replacements = listOf(
            "मोबाइल डेटा" to "mobile data",
            "एयरप्लेन मोड" to "airplane mode",
            "फ्लाइट मोड" to "airplane mode",
            "डेटा" to "mobile data",
            "फ्लैश लाइट" to "flashlight",
            "फ्लैशलाइट" to "flashlight",
            "बंद कर दो" to "band karo",
            "बंद कर दे" to "band kar de",
            "बंद करो" to "band karo",
            "बंद" to "band",
            "चालू कर दो" to "on",
            "चालू करो" to "on",
            "चालू" to "on",
            "खोल दो" to "khol do",
            "खोल दे" to "khol de",
            "खोलो" to "kholo",
            "ओपन करो" to "open karo",
            "ओपन" to "open",
            "बढ़ा दो" to "up",
            "बढ़ाओ" to "up",
            "कम कर दो" to "down",
            "कम करो" to "down",
            "स्क्रीन लॉक" to "lock screen",
            "लॉक स्क्रीन" to "lock screen",
            "लॉक करो" to "lock screen",
            "स्प्लिट स्क्रीन" to "split screen",
            "स्क्रॉल डाउन" to "scroll down",
            "नीचे स्क्रॉल" to "scroll down",
            "ऊपर स्क्रॉल" to "scroll up",
            "स्क्रीन पढ़ो" to "read screen",
            "होम स्क्रीन" to "home screen",
            "यूट्यूब" to "youtube",
            "व्हाट्सऐप" to "whatsapp",
            "व्हाट्सएप" to "whatsapp",
            "इंस्टाग्राम" to "instagram",
            "इंस्टा" to "instagram",
            "फेसबुक" to "facebook",
            "टेलीग्राम" to "telegram",
            "स्पॉटिफाई" to "spotify",
            "कैमरा" to "camera",
            "सेटिंग्स" to "settings",
            "सेटिंग" to "settings",
            "क्रोम" to "chrome",
            "गूगल" to "google",
            "मैप्स" to "maps",
            "मैप" to "maps",
            "गैलरी" to "gallery",
            "कैलकुलेटर" to "calculator",
            "टॉर्च" to "torch",
            "लाइट" to "light",
            "बत्ती" to "light",
            "जलाओ" to "on",
            "जला" to "on",
            "ऑन" to "on",
            "बुझाओ" to "off",
            "ऑफ" to "off",
            "आवाज़" to "volume",
            "आवाज" to "volume",
            "वॉल्यूम" to "volume",
            "तेज़" to "up",
            "तेज" to "up",
            "धीमी" to "down",
            "फुल" to "full",
            "मीडियम" to "medium",
            "म्यूट" to "mute",
            "साइलेंट" to "mute",
            "होम" to "home",
            "वापस" to "back",
            "पीछे" to "back",
            "बैक" to "back",
            "रीसेंट" to "recents",
            "नोटिफिकेशन" to "notifications",
            "स्क्रीनशॉट" to "screenshot",
            "रीस्टार्ट" to "reboot",
            "रीबूट" to "reboot",
            "रिकवरी" to "recovery",
            "टाइम" to "time",
            "समय" to "time",
            "तारीख" to "date",
            "डेट" to "date",
            "बैटरी" to "battery",
            "चार्जिंग" to "charging",
            "वाई-फाई" to "wifi",
            "वाईफाई" to "wifi",
            "ब्लूटूथ" to "bluetooth",
            "ब्राइटनेस" to "brightness",
            "रोशनी" to "brightness",
            "प्रतिशत" to "%",
            "परसेंट" to "%",
            "कॉल करो" to "call"
        )
        for ((hi, en) in replacements) {
            s = s.replace(hi, en)
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun handleDeviceCommand(
        context: Context,
        raw: String,
        lower: String,
        hasApiKey: Boolean
    ): String? {
        // 0. Pending reboot confirmation (prevents accidental restarts from voice noise)
        val pendingMode = pendingRebootMode
        if (pendingMode != null && System.currentTimeMillis() - pendingRebootTime <= REBOOT_CONFIRM_WINDOW_MS) {
            if (lower.contains("cancel") || lower.contains("mat karo") || lower.contains("rehne do") ||
                lower == "no" || lower == "nahi"
            ) {
                pendingRebootMode = null
                return "Reboot cancel kar diya Boss!"
            }
            if (lower.contains("confirm") || lower.contains("haan reboot") || lower.contains("yes reboot") ||
                lower.contains("haan restart") || lower.contains("yes restart")
            ) {
                pendingRebootMode = null
                val res = ChikuRoot.rebootDevice(pendingMode)
                return if (res.ok) "Phone reboot ho raha hai Boss!" else "Reboot ke liye Root access chahiye Boss!"
            }
        } else if (pendingMode != null) {
            pendingRebootMode = null
        }

        // 1. Root 1-tap Auto-Setup command (FIXED: .output instead of .message)
        if (lower.contains("root setup") || lower.contains("auto setup") ||
            lower.contains("permissions on") || lower.contains("accessibility on")
        ) {
            return ChikuRoot.autoGrantAllAndEnableAccessibility(context).output
        }

        // 2. Airplane / Flight Mode (checked BEFORE flashlight so "flight" never triggers "light")
        if (lower.contains("airplane") || lower.contains("flight mode") || lower.contains("aeroplane")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable")
            if (turnOn && !turnOff) return setAirplaneModeHybrid(context, true).message
            if (turnOff) return setAirplaneModeHybrid(context, false).message
            return launchIntentSafe(
                context,
                Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
                "Airplane mode settings khol di Boss!"
            ).message
        }

        // 3. Flashlight / Torch (word-boundary regex avoids matching words like "flight" or "highlight")
        if (lightWordRegex.containsMatchIn(lower)) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("jala") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("bujha") || lower.contains("stop")
            if (turnOn && !turnOff) return toggleFlashlight(context, true).message
            if (turnOff) return toggleFlashlight(context, false).message
        }

        // 4. Wi-Fi ON/OFF (Root direct toggle)
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setWifiHybrid(context, true).message
            if (turnOff) return setWifiHybrid(context, false).message
            return openWifiPanel(context).message
        }

        // 5. Mobile Data ON/OFF (Root direct toggle)
        if (lower.contains("mobile data") || lower.contains("cellular data") ||
            Regex("\\bdata\\b").containsMatchIn(lower) || Regex("\\binternet\\b").containsMatchIn(lower)
        ) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setMobileDataHybrid(context, true).message
            if (turnOff) return setMobileDataHybrid(context, false).message
        }

        // 6. Bluetooth ON/OFF (Root direct toggle)
        if (lower.contains("bluetooth")) {
            val turnOn = lower.contains("on") || lower.contains("chalu") || lower.contains("enable") || lower.contains("start")
            val turnOff = lower.contains("off") || lower.contains("band") || lower.contains("disable") || lower.contains("stop")
            if (turnOn && !turnOff) return setBluetoothHybrid(context, true).message
            if (turnOff) return setBluetoothHybrid(context, false).message
            return launchIntentSafe(
                context,
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "Bluetooth settings khol di Boss!"
            ).message
        }

        // 7. Brightness exact % / up / down (Root direct control)
        if (lower.contains("brightness") || lower.contains("roshni") || lower.contains("chamak")) {
            val pctMatch = Regex("(\\d{1,3})\\s*%?").find(lower)
            return when {
                pctMatch != null -> setBrightnessHybrid(context, pctMatch.groupValues[1].toInt()).message
                lower.contains("full") || lower.contains("max") -> setBrightnessHybrid(context, 100).message
                lower.contains("low") || lower.contains("min") || lower.contains("dim") -> setBrightnessHybrid(context, 15).message
                lower.contains("medium") || lower.contains("half") || lower.contains("aadhi") -> setBrightnessHybrid(context, 50).message
                lower.contains("up") || lower.contains("badha") || lower.contains("tez") || lower.contains("high") ->
                    adjustBrightnessHybrid(context, +20).message
                lower.contains("down") || lower.contains("kam") ->
                    adjustBrightnessHybrid(context, -20).message
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display/Brightness settings khol di Boss!"
                ).message
            }
        }

        // 8. Volume controls
        if (lower.contains("volume") || lower.contains("awaz") || lower.contains("aawaz") || lower.contains("sound")) {
            return when {
                lower.contains("max") || lower.contains("full") -> controlVolume(context, "max").message
                lower.contains("up") || lower.contains("badha") || lower.contains("tez") || lower.contains("high") ->
                    controlVolume(context, "up").message
                lower.contains("down") || lower.contains("kam") || lower.contains("low") || lower.contains("dhim") ->
                    controlVolume(context, "down").message
                lower.contains("mute") || lower.contains("silent") || lower.contains("band") ->
                    controlVolume(context, "mute").message
                else -> null
            }
        }

        // 9. Hybrid Navigation & Global Controls (Accessibility + Root backup)
        if (lower == "go home" || lower == "home" || lower == "home screen" || lower.contains("home jao")) {
            return performHybridNav("Home screen", { it.performHome() }, { ChikuRoot.keyEvent(3).ok }).message
        }
        if (lower == "go back" || lower == "back" || lower == "wapas" || lower.contains("piche jao") || lower.contains("back jao")) {
            return performHybridNav("Back", { it.performBack() }, { ChikuRoot.keyEvent(4).ok }).message
        }
        if (lower.contains("recent app") || lower == "recents" || lower.contains("background app")) {
            return performHybridNav("Recent apps", { it.performRecents() }, { ChikuRoot.keyEvent(187).ok }).message
        }
        if (lower.contains("open notification") || lower.contains("notification kholo") ||
            lower == "notifications" || lower == "notification"
        ) {
            return performHybridNav("Notifications", { it.performNotifications() }, { ChikuRoot.expandNotifications().ok }).message
        }
        if (lower.contains("quick settings") || lower.contains("control center")) {
            return performHybridNav("Quick Settings", { it.performQuickSettings() }, { ChikuRoot.expandQuickSettings().ok }).message
        }
        if (lower.contains("screenshot") || lower.contains("screen shot")) {
            return takeScreenshotHybrid(context).message
        }
        if (lower.contains("lock screen") || lower.contains("phone lock") || lower == "lock") {
            return lockScreenHybrid().message
        }
        if (lower.contains("split screen")) {
            return performHybridNav("Split screen", { it.performSplitScreen() }, { false }).message
        }
        if (lower.contains("power menu")) {
            return performHybridNav("Power menu", { it.performPowerDialog() }, { false }).message
        }
        if (lower.contains("scroll down") || lower.contains("niche scroll") || lower.contains("neeche scroll")) {
            return scrollHybrid(context, true).message
        }
        if (lower.contains("scroll up") || lower.contains("upar scroll")) {
            return scrollHybrid(context, false).message
        }

        // 10. Reboot / Recovery (safe 2-step confirmation)
        if (lower.contains("reboot") || lower.contains("restart phone") || lower.contains("phone restart")) {
            if (!ChikuRoot.isRootAvailable()) {
                return "Reboot ke liye Magisk/KernelSU mein Chiku AI ko Root allow karo Boss!"
            }
            val mode = if (lower.contains("recovery")) "recovery" else "normal"
            pendingRebootMode = mode
            pendingRebootTime = System.currentTimeMillis()
            val label = if (mode == "recovery") "Recovery mode mein reboot" else "Phone reboot"
            return "$label karne ke liye 30 second mein 'confirm reboot' bolo ya likho Boss!"
        }

        // 11. Time, Date & Battery
        if (lower.contains("time") || lower.contains("samay") || lower.contains("kitne baje") || lower.contains("baja hai")) {
            val time = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return "Abhi $time ho rahe hain Boss!"
        }
        if (lower.contains("date") || lower.contains("tarikh") || lower.contains("taareekh") || lower.contains("aaj kya din")) {
            val date = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date())
            return "Aaj $date hai Boss!"
        }
        if (lower.contains("battery") || lower.contains("charging") || lower.contains("charge kitna")) {
            return getBatteryInfo(context)
        }

        // 12. Dial Phone Number
        val dialRegex = Regex("(?:call|dial|phone lagao|call karo)\\s+([+]?[0-9][0-9\\s-]{4,})")
        dialRegex.find(lower)?.let { match ->
            return dialNumber(context, match.groupValues[1]).message
        }

        // 13. YouTube & Google search
        extractYouTubeQuery(raw)?.let { return openYouTubeSearch(context, it).message }
        extractGoogleQuery(raw)?.let { return openGoogleSearch(context, it).message }

        // 14. Close / Force-Stop App (Root power!)
        extractCloseAppName(lower)?.let { target ->
            val closeResult = closeAppByName(context, target)
            if (closeResult != null) return closeResult
            if (!hasApiKey) return "'$target' app phone mein nahi mila Boss!"
        }

        // 15. Direct Open App (falls back to Gemini when natural phrasing/typo isn't matched locally)
        extractAppName(lower)?.let { target ->
            val direct = tryOpenAppDirect(context, target)
            if (direct != null) return direct
            if (!hasApiKey) return "'$target' app phone mein nahi mila Boss!"
        }

        return null
    }

    private suspend fun processGeminiActions(context: Context, rawGeminiReply: String): String {
        val matches = actionTagRegex.findAll(rawGeminiReply).toList()
        val spokenText = rawGeminiReply.replace(actionTagRegex, "").replace(Regex("\\s+"), " ").trim()

        if (matches.isEmpty()) {
            return spokenText.ifEmpty { "Haan Boss, bolo!" }
        }

        var lastResult: ActionResult? = null
        var firstError: String? = null
        var previousWasAppOpen = false

        for (match in matches) {
            val type = match.groupValues[1].trim()
            val param = match.groupValues[2].trim()

            if (previousWasAppOpen) {
                delay(1500L)
            } else if (lastResult != null) {
                delay(650L)
            }

            val res = executeAction(context, type, param)
            lastResult = res
            if (!res.ok && firstError == null) {
                firstError = res.message
            }
            previousWasAppOpen = (type == "OPEN_APP" || type == "YOUTUBE_SEARCH" || type == "GOOGLE_SEARCH")
        }

        return when {
            firstError != null -> firstError
            spokenText.isNotEmpty() -> spokenText
            lastResult != null -> lastResult.message
            else -> "Done Boss!"
        }
    }

    private fun executeAction(context: Context, type: String, param: String): ActionResult {
        val pLower = param.lowercase(Locale.getDefault()).trim()
        return when (type) {
            "OPEN_APP" -> openAppByName(context, normalizeHindiKeywords(pLower))
            "CLOSE_APP" -> {
                val msg = closeAppByName(context, normalizeHindiKeywords(pLower))
                if (msg != null) ActionResult(!msg.contains("Root") && !msg.contains("safe nahi") && !msg.contains("fail") && !msg.contains("band nahi"), msg)
                else ActionResult(false, "'$param' app phone mein nahi mila Boss!")
            }
            "YOUTUBE_SEARCH" -> openYouTubeSearch(context, param)
            "GOOGLE_SEARCH" -> openGoogleSearch(context, param)
            "DIAL" -> dialNumber(context, param)
            "TORCH" -> toggleFlashlight(context, pLower == "on" || pLower == "true")
            "WIFI" -> when (pLower) {
                "on", "true", "enable" -> setWifiHybrid(context, true)
                "off", "false", "disable" -> setWifiHybrid(context, false)
                else -> openWifiPanel(context)
            }
            "DATA" -> setMobileDataHybrid(context, pLower != "off" && pLower != "false" && pLower != "disable")
            "BLUETOOTH" -> when (pLower) {
                "on", "true", "enable" -> setBluetoothHybrid(context, true)
                "off", "false", "disable" -> setBluetoothHybrid(context, false)
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                )
            }
            "AIRPLANE" -> when (pLower) {
                "on", "true", "enable" -> setAirplaneModeHybrid(context, true)
                "off", "false", "disable" -> setAirplaneModeHybrid(context, false)
                else -> launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
                    "Airplane mode settings khol di Boss!"
                )
            }
            "BRIGHTNESS" -> {
                val num = Regex("(\\d{1,3})").find(pLower)?.groupValues?.get(1)?.toIntOrNull()
                when {
                    num != null -> setBrightnessHybrid(context, num)
                    pLower == "up" -> adjustBrightnessHybrid(context, +20)
                    pLower == "down" -> adjustBrightnessHybrid(context, -20)
                    pLower == "max" || pLower == "full" -> setBrightnessHybrid(context, 100)
                    pLower == "min" || pLower == "low" -> setBrightnessHybrid(context, 15)
                    else -> launchIntentSafe(
                        context,
                        Intent(Settings.ACTION_DISPLAY_SETTINGS),
                        "Display settings khol di Boss!"
                    )
                }
            }
            "VOLUME" -> controlVolume(context, pLower)
            "HOME" -> performHybridNav("Home screen", { it.performHome() }, { ChikuRoot.keyEvent(3).ok })
            "BACK" -> performHybridNav("Back", { it.performBack() }, { ChikuRoot.keyEvent(4).ok })
            "RECENTS" -> performHybridNav("Recent apps", { it.performRecents() }, { ChikuRoot.keyEvent(187).ok })
            "NOTIFICATIONS" -> performHybridNav("Notifications", { it.performNotifications() }, { ChikuRoot.expandNotifications().ok })
            "QUICK_SETTINGS" -> performHybridNav("Quick Settings", { it.performQuickSettings() }, { ChikuRoot.expandQuickSettings().ok })
            "SCREENSHOT" -> takeScreenshotHybrid(context)
            "LOCK_SCREEN" -> lockScreenHybrid()
            "POWER_MENU" -> performHybridNav("Power menu", { it.performPowerDialog() }, { false })
            "SPLIT_SCREEN" -> performHybridNav("Split screen", { it.performSplitScreen() }, { false })
            "SCROLL" -> scrollHybrid(context, !pLower.equals("up", true))
            "CLICK_TEXT" -> performClickText(context, param)
            "TYPE_TEXT" -> performTypeText(context, param)
            "SETTINGS" -> launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!")
            "AUTO_SETUP" -> {
                val res = ChikuRoot.autoGrantAllAndEnableAccessibility(context)
                ActionResult(res.ok, res.output)
            }
            else -> ActionResult(false, "Ye action abhi supported nahi hai Boss.")
        }
    }

    // ---------- HYBRID ROOT + ACCESSIBILITY HELPERS ----------

    private fun performHybridNav(
        label: String,
        accessibilityBlock: (ChikuAccessibilityService) -> Boolean,
        rootBlock: () -> Boolean
    ): ActionResult {
        val access = ChikuAccessibilityService.instance
        if (access != null && accessibilityBlock(access)) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        if (ChikuRoot.isRootAvailable() && rootBlock()) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        return ActionResult(false, "$label ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun scrollHybrid(context: Context, forward: Boolean): ActionResult {
        val label = if (forward) "Scroll down" else "Scroll up"
        val access = ChikuAccessibilityService.instance
        if (access != null && access.scrollScreen(forward)) {
            return ActionResult(true, "$label kar diya Boss!")
        }
        if (ChikuRoot.isRootAvailable()) {
            val metrics = context.resources.displayMetrics
            val cx = (metrics.widthPixels * 0.5f).toInt()
            val startY = (metrics.heightPixels * if (forward) 0.72f else 0.30f).toInt()
            val endY = (metrics.heightPixels * if (forward) 0.28f else 0.72f).toInt()
            if (ChikuRoot.swipe(cx, startY, cx, endY, 320).ok) {
                return ActionResult(true, "$label kar diya Boss!")
            }
        }
        return ActionResult(false, "Scroll ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun takeScreenshotHybrid(context: Context): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.takeScreenshot(context)
            if (res.ok) return ActionResult(true, res.output)
        }
        val access = ChikuAccessibilityService.instance
        if (access != null && access.performScreenshot()) {
            return ActionResult(true, "Screenshot le liya Boss!")
        }
        return ActionResult(false, "Screenshot ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun lockScreenHybrid(): ActionResult {
        if (ChikuRoot.isRootAvailable() && ChikuRoot.lockScreen().ok) {
            return ActionResult(true, "Screen lock kar di Boss!")
        }
        val access = ChikuAccessibilityService.instance
        if (access != null && access.performLockScreen()) {
            return ActionResult(true, "Screen lock kar di Boss!")
        }
        return ActionResult(false, "Screen lock ke liye Root ya Accessibility allow karo Boss!")
    }

    private fun setWifiHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setWifi(enable)
            if (res.ok) return ActionResult(true, if (enable) "Wi-Fi ON kar diya Boss!" else "Wi-Fi OFF kar diya Boss!")
        }
        return openWifiPanel(context)
    }

    private fun setMobileDataHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setMobileData(enable)
            if (res.ok) return ActionResult(true, if (enable) "Mobile Data ON kar diya Boss!" else "Mobile Data OFF kar diya Boss!")
        }
        val fallbackIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
        }
        return launchIntentSafe(
            context,
            fallbackIntent,
            "Direct data toggle ke liye Root chahiye — Internet panel khol diya Boss!"
        )
    }

    private fun setBluetoothHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setBluetooth(enable)
            if (res.ok) return ActionResult(true, if (enable) "Bluetooth ON kar diya Boss!" else "Bluetooth OFF kar diya Boss!")
        }
        return launchIntentSafe(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS), "Bluetooth settings khol di Boss!")
    }

    private fun setAirplaneModeHybrid(context: Context, enable: Boolean): ActionResult {
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setAirplaneMode(enable)
            if (res.ok) return ActionResult(true, if (enable) "Airplane Mode ON kar diya Boss!" else "Airplane Mode OFF kar diya Boss!")
        }
        return launchIntentSafe(
            context,
            Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
            "Airplane mode settings khol di Boss!"
        )
    }

    private fun setBrightnessHybrid(context: Context, percent: Int): ActionResult {
        val safePct = percent.coerceIn(1, 100)
        if (ChikuRoot.isRootAvailable()) {
            val res = ChikuRoot.setBrightnessPercent(safePct)
            if (res.ok) return ActionResult(true, "Brightness $safePct% kar di Boss!")
        }
        return launchIntentSafe(
            context,
            Intent(Settings.ACTION_DISPLAY_SETTINGS),
            "Brightness ke liye Root chahiye — Display settings khol di Boss!"
        )
    }

    private fun adjustBrightnessHybrid(context: Context, deltaPct: Int): ActionResult {
        val currentRaw = try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        } catch (_: Exception) {
            128
        }
        val currentPct = (currentRaw * 100 / 255).coerceIn(5, 100)
        return setBrightnessHybrid(context, (currentPct + deltaPct).coerceIn(5, 100))
    }

    private fun performClickText(context: Context, target: String): ActionResult {
        val service = ChikuAccessibilityService.instance
        if (service == null) {
            if (ChikuRoot.isRootAvailable()) {
                ChikuRoot.enableAccessibilityOnly(context)
                return ActionResult(false, "Accessibility auto-ON kar diya Boss! 2 second baad phir try karo.")
            }
            return ActionResult(false, "Button click ke liye Accessibility ON karo Boss!")
        }
        return if (service.clickTextOnScreen(target)) {
            ActionResult(true, "'$target' par click kar diya Boss!")
        } else {
            ActionResult(false, "Screen par '$target' button nahi mila Boss.")
        }
    }

    private fun performTypeText(context: Context, text: String): ActionResult {
        val service = ChikuAccessibilityService.instance
        if (service == null) {
            if (ChikuRoot.isRootAvailable()) {
                ChikuRoot.enableAccessibilityOnly(context)
                return ActionResult(false, "Accessibility auto-ON kar diya Boss! 2 second baad phir try karo.")
            }
            return ActionResult(false, "Type karne ke liye Accessibility ON karo Boss!")
        }
        return if (service.typeTextOnScreen(text)) {
            ActionResult(true, "'$text' type kar diya Boss!")
        } else {
            ActionResult(false, "Screen par koi active text box nahi mila Boss.")
        }
    }

    private fun toggleFlashlight(context: Context, enable: Boolean): ActionResult {
        return try {
            val camManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var backFlashId: String? = null
            var anyFlashId: String? = null
            for (id in camManager.cameraIdList) {
                val chars = camManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    if (anyFlashId == null) anyFlashId = id
                    if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                        backFlashId = id
                        break
                    }
                }
            }
            val camId = backFlashId ?: anyFlashId
            if (camId != null) {
                camManager.setTorchMode(camId, enable)
                ActionResult(true, if (enable) "Flashlight ON kar di Boss!" else "Flashlight OFF kar di Boss!")
            } else {
                ActionResult(false, "Is phone mein flashlight nahi mili Boss.")
            }
        } catch (_: Exception) {
            ActionResult(false, "Flashlight control nahi ho paya Boss.")
        }
    }

    private fun controlVolume(context: Context, mode: String): ActionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return try {
            when (mode) {
                "max", "full" -> {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Media volume full kar diya Boss!")
                }
                "up" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Volume badha diya Boss!")
                }
                "down" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Volume kam kar diya Boss!")
                }
                "mute", "silent" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    ActionResult(true, "Media mute kar diya Boss!")
                }
                else -> ActionResult(false, "Volume command samajh nahi aaya Boss.")
            }
        } catch (_: Exception) {
            ActionResult(false, "Volume change blocked hai (Do Not Disturb check karo Boss).")
        }
    }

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
        } catch (_: Exception) {
            "Battery check karne mein error aaya."
        }
    }

    private fun dialNumber(context: Context, rawDigits: String): ActionResult {
        val digits = rawDigits.replace(Regex("[^+0-9]"), "")
        if (digits.length < 3) return ActionResult(false, "Valid phone number bolo Boss!")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")),
            "$digits dialer mein daal diya Boss!"
        )
    }

    private fun openYouTubeSearch(context: Context, query: String): ActionResult {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")),
            "YouTube par '$query' search kar diya Boss!"
        )
    }

    private fun openGoogleSearch(context: Context, query: String): ActionResult {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return launchIntentSafe(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")),
            "Google par '$query' khol diya Boss!"
        )
    }

    private fun openWifiPanel(context: Context): ActionResult {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        return launchIntentSafe(context, intent, "Wi-Fi / Internet panel khol diya Boss!")
    }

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

    private fun stripNaturalFillers(raw: String): String {
        return raw.replace(
            Regex("\\b(bhai|yaar|zara|please|plz|ek kaam karo|mere liye|app|the|mera|meri)\\b"),
            " "
        ).replace(Regex("\\s+"), " ").trim()
    }

    private fun extractCloseAppName(lower: String): String? {
        val patterns = listOf(
            Regex("^(?:close|kill|stop|force stop)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:band karo|band kar do|band kar de|band kar|close karo|close kar do|kill karo|kill kar do|stop karo)$")
        )
        val blocked = setOf(
            "light", "torch", "flashlight", "batti", "wifi", "wi-fi", "data", "mobile data",
            "net", "internet", "bluetooth", "airplane", "airplane mode", "flight mode",
            "volume", "awaz", "aawaz", "sound", "screen", "phone", "mobile", "chiku"
        )
        for (p in patterns) {
            p.find(lower)?.let { match ->
                val candidate = stripNaturalFillers(match.groupValues[1])
                if (candidate.isNotEmpty() && candidate !in blocked) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun extractAppName(lower: String): String? {
        val patterns = listOf(
            Regex("^(?:open|launch|start)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:kholo|khol do|khol de|open karo|open kar do|chalu karo|start karo)$")
        )
        val blocked = setOf(
            "light", "torch", "flashlight", "wifi", "wi-fi", "data", "mobile data",
            "bluetooth", "airplane mode", "notifications", "notification", "quick settings"
        )
        for (p in patterns) {
            p.find(lower)?.let { match ->
                val candidate = stripNaturalFillers(match.groupValues[1])
                if (candidate.isNotEmpty() && candidate !in blocked && !candidate.contains("khol kar")) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun resolvePackageByName(context: Context, nameInput: String): Pair<String, String>? {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return null
        val pm = context.packageManager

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
            "calculator" to "com.google.android.calculator",
            "paytm" to "net.one97.paytm",
            "phonepe" to "com.phonepe.app",
            "gpay" to "com.google.android.apps.nbu.paisa.user"
        )

        aliases[name]?.let { pkg ->
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                return pkg to name.replaceFirstChar { it.uppercase() }
            }
        }

        return try {
            val mainIntent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
            val apps = pm.queryIntentActivities(mainIntent, 0)
            val matched = apps.firstOrNull { resolveInfo ->
                val label = resolveInfo.loadLabel(pm).toString().lowercase(Locale.getDefault())
                label == name || label.contains(name)
            }
            if (matched != null) {
                matched.activityInfo.packageName to matched.loadLabel(pm).toString()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun tryOpenAppDirect(context: Context, nameInput: String): String? {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return null

        when {
            name.contains("wifi") || name.contains("wi-fi") || name.contains("internet") ->
                return openWifiPanel(context).message
            name.contains("bluetooth") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                ).message
            name.contains("brightness") || name.contains("display") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display settings khol di Boss!"
                ).message
            name.contains("setting") ->
                return launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!").message
            name.contains("camera") ->
                return launchIntentSafe(
                    context,
                    Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                    "Camera khol diya Boss!"
                ).message
        }

        val resolved = resolvePackageByName(context, name) ?: return null
        val (pkg, label) = resolved
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return "$label start nahi ho paya Boss."
        return launchIntentSafe(context, launch, "$label khol diya Boss!").message
    }

    private fun openAppByName(context: Context, nameInput: String): ActionResult {
        val name = nameInput.trim().lowercase(Locale.getDefault())
        if (name.isEmpty()) return ActionResult(false, "App ka naam bolo Boss!")

        when {
            name.contains("wifi") || name.contains("wi-fi") || name.contains("internet") ->
                return openWifiPanel(context)
            name.contains("bluetooth") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "Bluetooth settings khol di Boss!"
                )
            name.contains("brightness") || name.contains("display") ->
                return launchIntentSafe(
                    context,
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    "Display settings khol di Boss!"
                )
            name.contains("setting") ->
                return launchIntentSafe(context, Intent(Settings.ACTION_SETTINGS), "Settings khol di Boss!")
            name.contains("camera") ->
                return launchIntentSafe(
                    context,
                    Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                    "Camera khol diya Boss!"
                )
        }

        val resolved = resolvePackageByName(context, name)
            ?: return ActionResult(false, "'$name' app phone mein nahi mila Boss!")
        val (pkg, label) = resolved
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return ActionResult(false, "$label start nahi ho paya Boss.")
        return launchIntentSafe(context, launch, "$label khol diya Boss!")
    }

    private fun closeAppByName(context: Context, nameInput: String): String? {
        val resolved = resolvePackageByName(context, nameInput) ?: return null
        if (!ChikuRoot.isRootAvailable()) {
            return "App force-stop karne ke liye Root access allow karo Boss!"
        }
        val (pkg, label) = resolved
        val res = ChikuRoot.forceStopPackage(pkg)
        return if (res.ok) {
            "$label band kar diya Boss!"
        } else {
            res.output.ifBlank { "$label band nahi ho paya Boss." }
        }
    }

    private fun launchIntentSafe(context: Context, intent: Intent, successMsg: String): ActionResult {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            ActionResult(true, successMsg)
        } catch (_: Exception) {
            val access = ChikuAccessibilityService.instance
            if (access != null) {
                try {
                    access.startActivity(intent)
                    return ActionResult(true, successMsg)
                } catch (_: Exception) {
                }
            }
            ActionResult(false, "App open blocked hua Boss. Overlay permission check kar lo!")
        }
    }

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
            lower.contains("joke") || lower.contains("chutkula") || lower.contains("hasa") -> jokes.random()
            lower.contains("motivat") || lower.contains("quote") || lower.contains("suvichar") -> quotes.random()
            lower.contains("thank") || lower.contains("shukriya") || lower.contains("dhanyawad") -> "Welcome Boss! Hamesha ready hoon."
            lower.contains("love you") || lower.contains("pyaar") -> "Aww, main bhi hamesha tumhare saath hoon Boss!"
            lower.contains("bye") || lower.contains("alvida") -> "Bye Boss! Jab zaroorat ho bas mujhe bula lena."
            lower.contains("help") || lower.contains("kya kar sakti") || lower.contains("commands") ->
                "Main apps open/close, Wi-Fi, Data, Bluetooth, Airplane mode, Brightness %, Torch, Volume, Back/Home/Scroll, Screenshot, Lock, Screen Click/Type, aur AI answers de sakti hoon!"
            else -> null
        }
    }

    private fun askGemini(apiKey: String, prompt: String, screenContext: String?): GeminiResult {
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

            val userPrompt = if (!screenContext.isNullOrBlank()) {
                "User asked: \"$prompt\"\n\nCurrent screen text: $screenContext"
            } else {
                prompt
            }
            contentsArray.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            })

            val systemPrompt = "You are Chiku, a smart, cute Android floating AI assistant with Hybrid Root + Accessibility phone control. " +
                "Reply briefly (1-2 short sentences) in the user's language (natural Hinglish if user speaks Hinglish/Hindi). " +
                "No markdown (*, #, bullets) because replies are spoken aloud.\n" +
                "When the user wants a phone action, prefix your reply with exact tags:\n" +
                "[ACTION:OPEN_APP|app name]\n" +
                "[ACTION:CLOSE_APP|app name]\n" +
                "[ACTION:YOUTUBE_SEARCH|query]\n" +
                "[ACTION:GOOGLE_SEARCH|query]\n" +
                "[ACTION:DIAL|phone digits]\n" +
                "[ACTION:TORCH|on] or [ACTION:TORCH|off]\n" +
                "[ACTION:WIFI|on] or [ACTION:WIFI|off]\n" +
                "[ACTION:DATA|on] or [ACTION:DATA|off]\n" +
                "[ACTION:BLUETOOTH|on] or [ACTION:BLUETOOTH|off]\n" +
                "[ACTION:AIRPLANE|on] or [ACTION:AIRPLANE|off]\n" +
                "[ACTION:BRIGHTNESS|1-100 or up/down/max/min]\n" +
                "[ACTION:VOLUME|up/down/max/mute]\n" +
                "[ACTION:HOME], [ACTION:BACK], [ACTION:RECENTS], [ACTION:NOTIFICATIONS], [ACTION:QUICK_SETTINGS]\n" +
                "[ACTION:SCREENSHOT], [ACTION:LOCK_SCREEN], [ACTION:SPLIT_SCREEN], [ACTION:POWER_MENU]\n" +
                "[ACTION:SCROLL|down] or [ACTION:SCROLL|up]\n" +
                "[ACTION:CLICK_TEXT|visible button label]\n" +
                "[ACTION:TYPE_TEXT|text to type]\n" +
                "[ACTION:SETTINGS], [ACTION:AUTO_SETUP]\n" +
                "Never reboot automatically; if user asks to reboot/restart, ask them to say 'confirm reboot'.\n" +
                "For normal chat or knowledge questions, do NOT output any [ACTION:...] tag."

            val body = JSONObject().apply {
                put("system_instruction", JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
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

            if (code == 400 || code == 401 || code == 403) return GeminiResult(null, authError = true)
            if (code !in 200..299 || responseText.isEmpty()) return GeminiResult(null)

            val json = JSONObject(responseText)
            val candidates = json.optJSONArray("candidates") ?: return GeminiResult(null)
            if (candidates.length() == 0) return GeminiResult(null)
            val parts = candidates.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return GeminiResult(null)

            var rawAnswer: String? = null
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val txt = part.optString("text", "").trim()
                if (txt.isNotEmpty()) {
                    rawAnswer = cleanMarkdown(txt)
                    break
                }
            }

            if (rawAnswer != null) {
                val historyReply = rawAnswer.replace(actionTagRegex, "").replace(Regex("\\s+"), " ").trim()
                if (historyReply.isNotEmpty()) {
                    synchronized(historyLock) {
                        conversationHistory.add("user" to prompt)
                        conversationHistory.add("model" to historyReply)
                        while (conversationHistory.size > MAX_HISTORY_PAIRS * 2) {
                            conversationHistory.removeAt(0)
                        }
                    }
                }
            }

            GeminiResult(rawAnswer)
        } catch (_: Exception) {
            GeminiResult(null)
        } finally {
            conn?.disconnect()
        }
    }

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
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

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
        } catch (_: Exception) {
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
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun stripQuestionFillers(raw: String): String {
        return raw.replace(
            Regex("(?i)\\b(what is|who is|tell me about|explain|define|kya hai|kaun hai|kaun tha|kya hota hai|ke bare mein batao|batao|bataiye|please)\\b"),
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

    private fun shortenForBubble(text: String): String {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        val sentences = clean.split(Regex("(?<=[.!?।])\\s+"))
        val combined = sentences.take(2).joinToString(" ")
        return if (combined.length > 230) combined.take(227).trimEnd() + "..." else combined
    }
}
