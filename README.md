# AirDive — Skydive-Style Voice & Screen Agent for Android

**AirDive** is a native Kotlin & Jetpack Compose voice-and-vision agent for Android (Android 11+ / API 30+) inspired by OpenAI Skydive. It floats over any app, sees your live screen in real time, listens to your voice (or typed instructions in the same session), and either **operates your phone for you** or **guides you with on-screen pointers, highlights, and notes**.

---

## Features

- **Real-Time Screen Vision + Set-of-Mark Grounding**: Uses Android 11+ `AccessibilityService.takeScreenshot()` (no repeated screen-cast popups) combined with a structured Set-of-Mark UI tree (`[1]`, `[2]`, …) for pixel-accurate tapping, typing, scrolling, and swiping across any app.
- **Voice + Text in One Floating Session**: Start by speaking, switch to typing inside the floating HUD pill mid-session, and **steer or interrupt AirDive mid-task** (*"No, tap the second one"* or *"Stop"*).
- **Full Skydive Mode + Guide-Only Mode**:
  - **Auto-Act**: Opens apps, taps, double-taps, long-presses, types text, scrolls, and navigates (`Back`, `Home`, `Recents`, `Notifications`).
  - **Guide-Only**: Never auto-clicks — draws animated glowing pointers, highlight boxes, and floating notes on top of your screen.
- **Free Gemini API First (Plus OpenAI-Compatible)**:
  - Pre-configured for **Google AI Studio Free Tier** (`gemini-3.5-flash-lite`, `gemini-3.8-flash`, `gemini-3.6-flash`, plus live model fetcher for your key).
  - Also supports **OpenRouter (`:free` vision models), Groq, OpenAI, or local Ollama**.
  - Free-tier rate-limit pacing + automatic HTTP 429 retry backoff.
- **Safety Guardrails & Privacy**:
  - **Sensitive Action Confirmation**: Pauses and shows an inline **Allow / Skip** banner before tapping buttons matching payment, purchase, transfer, UPI, delete, or uninstall actions.
  - **Android Keystore AES-256-GCM** encryption for your API key at rest.
  - Direct device-to-provider calls — no middleman servers.

---

## Quick Setup on Android

1. **Install the APK**: Download `AirDive-v1.0.0.apk` from the [Releases](../../releases) tab (or build with `./gradlew assembleDebug`) and install it on your Android 11+ phone.
2. **Get a Free Gemini API Key (30 seconds)**:
   - Open [Google AI Studio API Keys](https://aistudio.google.com/apikey) and create a free API key (no credit card required).
   - *(Note: Google's Gemini Pro consumer app subscription is separate from API keys — AI Studio provides a free API tier for Flash & Flash-Lite models.)*
   - Paste the key in AirDive's **AI & Key** tab and tap **Test Connection**.
3. **Grant Permissions** (via AirDive's 1-tap Setup Checklist):
   - **Draw Over Other Apps**
   - **Microphone**
   - **Accessibility Service (`AirDive Voice Agent`)**
     > **Android 13 / 14 / 15 Sideload Tip**: If Android grays out the Accessibility toggle with *"Restricted setting"*, open **Android Settings → Apps → AirDive → ⋮ (top-right menu) → Allow restricted settings**, then return to Accessibility settings and enable **AirDive Voice Agent**.
4. **Launch**: Tap **Start Floating HUD**, switch to any app, and tap the glowing orb or mic icon to tell AirDive what to do!

---

## Building from Source

```bash
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is generated at:
`app/build/outputs/apk/debug/app-debug.apk`
