# Chiku AI

**Chiku AI** is an animated floating Android AI assistant built in Kotlin. It floats on top of other apps using a transparent overlay, listens via voice or text, replies aloud with Text-to-Speech (TTS), executes instant offline phone commands, and answers questions using built-in offline chat, zero-key web lookups (DuckDuckGo & Wikipedia), or an optional Gemini API key.

---

## Features

- **Animated Floating Avatar (`ChikuOverlayService`)**
  - Transparent `WindowManager` overlay with your custom avatar (`chiku_avatar.png`).
  - Continuous idle floating, breathing, and gentle sway animations.
  - Drag anywhere on screen; quick-tap the avatar to start or stop listening.
  - Live speech bubble above Chiku plus a compact floating pill bar: **Mic (`🎤`)**, **Chat (`💬`)**, and **Close (`✕`)**.
- **Voice Input & Voice Output**
  - Supports **Hinglish / English (`en-IN`)** and **Hindi (`hi-IN`)** speech recognition with live partial captions.
  - Speaks replies aloud using Android `TextToSpeech`.
- **Overlay Chat & In-App Test Chat**
  - Type directly over any app using the floating chat bar (`💬`).
  - Test prompts immediately inside the app via the **Instant Test Chat** card in `MainActivity`.
- **Smart Command & Answer Pipeline (`ChikuBrain`)**
  1. **Wake-word stripping** (e.g., `"Hey Chiku"`, `"Ok Chiku"`, `"Suno Chiku"`).
  2. **Instant offline device actions** (Torch, Volume, Navigation, Time, Date, Battery, Dialer, YouTube/Google search, App launcher).
  3. **Basic offline math calculator** (two-number arithmetic in English or Hinglish).
  4. **Optional Gemini AI** (`gemini-3.5-flash-lite` via REST API) when you save a free Google AI Studio API key, with short multi-turn memory.
  5. **Built-in offline Hinglish chat** (greetings, jokes, motivation/quotes, identity, help).
  6. **Zero-key online knowledge** fallback via **DuckDuckGo Instant Answer API** and **Wikipedia Opensearch + Summary API** (auto-uses Hindi Wikipedia for Devanagari queries).
- **Phone Navigation Control (`ChikuAccessibilityService`)**
  - Optional Accessibility Service for **Home**, **Back**, **Recent Apps**, **Notifications**, and **Scroll Up/Down** commands.

---

## Example Commands

Chiku understands Hindi, Hinglish, and English commands via voice or text:

| Category | Example Commands |
| :--- | :--- |
| **Flashlight** | `torch on`, `flashlight off`, `batti chalu karo`, `light band karo` |
| **Volume** | `volume up`, `awaz badhao`, `volume down`, `awaz kam karo`, `mute` |
| **Navigation** *(Accessibility required)* | `go home`, `go back`, `recent apps`, `open notifications`, `scroll down`, `scroll up` |
| **Time, Date & Battery** | `time kya hua`, `aaj kya date hai`, `battery kitna hai` |
| **Call / Dial** | `call 9876543210`, `dial 1234567890` *(opens dialer safely)* |
| **Open Apps** | `open whatsapp`, `youtube kholo`, `camera chalu karo`, `settings open karo`, `wifi`, `bluetooth` |
| **Web & Video Search** | `youtube par arijit singh chalao`, `play lofi on youtube`, `google par weather search karo` |
| **Quick Math** | `25 + 40`, `100 minus 35`, `12 guna 8`, `50 divide by 2` |
| **Chat & Knowledge** | `hello`, `kaise ho`, `joke sunao`, `motivate me`, `Taj Mahal kya hai` |

---

## Project Structure

```text
ChikuAI/
├── .github/workflows/
│   └── build.yml                               # GitHub Actions APK build & release workflow
├── build.gradle.kts                            # Root Gradle plugins (AGP 8.5.0, Kotlin 1.9.24)
├── settings.gradle.kts                         # Repository & module configuration
├── gradle.properties                           # AndroidX & JVM memory settings
├── README.md
└── app/
    ├── build.gradle.kts                        # App config (com.chiku.ai, SDK 26–34)
    └── src/main/
        ├── AndroidManifest.xml                 # Permissions, services & package <queries>
        ├── assets/
        │   └── chiku_avatar.png                # Transparent floating avatar image
        ├── res/xml/
        │   └── accessibility_service_config.xml
        └── java/com/chiku/ai/
            ├── MainActivity.kt                 # Control panel, permissions, test chat & settings
            ├── ChikuOverlayService.kt          # Floating avatar, animations, mic, TTS & chat box
            ├── ChikuAccessibilityService.kt    # Back, Home, Recents, Notifications & Scroll actions
            └── ChikuBrain.kt                   # Command router, offline chat, Gemini & Wiki/DDG
```

> **Note:** Place your transparent peacock/character PNG at `app/src/main/assets/chiku_avatar.png`. If the file is missing, Chiku falls back to the default Android app icon.

---

## Build & Release with GitHub Actions

1. **Add all project files** (`settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `app/...`, and `app/src/main/assets/chiku_avatar.png`) to your GitHub repository first.
2. **Add `.github/workflows/build.yml` last** so GitHub Actions does not trigger a build before all source files exist.
3. **Enable Release permissions** (if using the GitHub Release workflow):
   - Go to **Settings → Actions → General → Workflow permissions**.
   - Select **Read and write permissions** and click **Save**.
4. **Download your APK:**
   - Open the **Actions** tab and wait for the green checkmark.
   - Download the APK directly from your repo's **Releases** section (e.g., `ChikuAI-v1.0.x.apk`) or from the workflow **Artifacts**.

### Why `assembleDebug`?
The workflow runs `gradle assembleDebug` so the generated APK is automatically debug-signed and installs directly on Android phones without needing a custom release keystore (an unsigned `assembleRelease` APK fails with *"App not installed"*).

### Manual-Only Builds (Optional)
To stop builds from running on every commit and only build when you click **Actions → Run workflow**, remove the `push:` block under `on:` in `.github/workflows/build.yml`.

---

## First-Time App Setup on Android

1. Install the downloaded `.apk` on your Android device (Android 8.0 / API 26 or newer).
   *(If upgrading from an earlier test build, uninstall the old APK first for a clean install.)*
2. Open **Chiku AI** and grant:
   - **Display over other apps** (Overlay permission — required).
   - **Microphone** (required for voice input).
   - **Notifications** (Android 13+ — for the foreground service notification).
   - **Accessibility Service** *(optional)* — tap **Enable Accessibility (Back/Home/Scroll)** and turn on **Chiku AI** if you want navigation and scroll commands.
3. Choose your preferred **Voice Recognition Language** (`Hinglish / English` or `Hindi`).
4. *(Optional)* Paste a free **Gemini API Key** from Google AI Studio and tap **Save Key** to enable full AI replies. Leave it blank to use free offline commands + Wikipedia/DuckDuckGo mode.
5. Tap **Start Chiku AI** — Chiku will appear floating on your screen. Tap her or press `🎤` to speak, or press `💬` to type.

---

## Tech Stack & Requirements

- **Language:** Kotlin `1.9.24` (JVM target `17`)
- **Android SDK:** `minSdk = 26`, `compileSdk = 34`, `targetSdk = 34`
- **Build System:** Gradle `8.7`, Android Gradle Plugin `8.5.0`, JDK `17`
- **Dependencies:**
  - `androidx.core:core-ktx:1.13.1`
  - `androidx.appcompat:appcompat:1.7.0`
  - `com.google.android.material:material:1.12.0`
  - `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1`
- **Required `gradle.properties`:**
  
```properties
  android.useAndroidX=true
  org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
  
```

---

## Troubleshooting

- **Build fails at `:app:debugRuntimeClasspath` (AndroidX error):** Ensure `gradle.properties` exists at the repository root and contains `android.useAndroidX=true`.
- **GitHub Release fails with `403 Forbidden`:** Go to **Settings → Actions → General → Workflow permissions**, enable **Read and write permissions**, and re-run the workflow.
- **Voice input says engine not found or network issue:** Check that Google Speech Services is installed/updated and your internet connection is active. You can still type anytime using the `💬` overlay button or **Instant Test Chat**.
- **Back / Home / Scroll commands ask to enable Accessibility:** Open Android **Settings → Accessibility → Chiku AI** and toggle it ON.
- **Gemini API Key error:** Verify your key is valid and has quota remaining, or tap **Clear** to switch back to free Offline/Wiki/DuckDuckGo mode.

---

## Privacy Note

- If you enter a Gemini API key, it is stored locally on your device inside Android `SharedPreferences` (`chiku_prefs`) and sent only to Google's Gemini API endpoint when processing a query.
- Chiku AI does not include any custom backend server; voice recognition, TTS, DuckDuckGo, Wikipedia, and optional Gemini requests go directly to their respective services.
