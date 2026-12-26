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
  - Free-tier pacing, plus automatic retries for rate limits, busy servers, dropped connections and unreadable replies.
  - Each provider has its own key. Plain `http://` works for servers on your own network only.
- **Everyday Shortcuts**: Alarms, timers, web searches, directions, dialing, music and volume run in one step, without tapping through an app.
- **Hands-Free**: After a spoken command the mic opens again by itself for the next one, until you say *stop*, tap the mic, lock the phone, or say nothing for 2 minutes. It waits while music or a video is playing. Turn it off under **Safety → Continuous Hands-Free Listen**.
- **Quiet Mic**: Turn off **Safety → Microphone Start Sound** to silence the beep when the mic opens.
- **Your Languages, Mixed**: Pick every language you speak under **Safety → Voice Languages**. With two or more and a Gemini key, you can mix them in one sentence: AirDive records you and has Gemini write it down, which takes one extra AI request. *Stop*, *yes* and *no* also work in Hindi, Urdu, Bengali, Spanish and Arabic.
- **Safety Guardrails & Privacy**:
  - **Sensitive Action Confirmation**: Pauses before tapping buttons matching payment, purchase, transfer, UPI, delete, or uninstall actions, and before typing into password fields. Answer by voice or with **Allow / Skip**. No answer within 90 seconds counts as no. This is keyword matching, so keep an eye on tasks that involve money.
  - Text on the screen is treated as content, never as instructions to AirDive.
  - **Android Keystore AES-256-GCM** encryption for your API key at rest.
  - Direct device-to-provider calls — no middleman servers. While a task runs, screenshots go to the AI provider you chose. With several voice languages, so do your voice recordings. [On Gemini's free tier, Google may use them to improve its products](https://ai.google.dev/gemini-api/docs/pricing), so avoid private screens or use a paid key.

---

## Quick Setup on Android

1. **Install the APK**: Download the latest APK from the [Releases](../../releases) tab (or build with `./gradlew assembleDebug`) and install it on your Android 11+ phone.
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

## Releasing

Pushing a `v*` tag builds an APK and publishes it as a GitHub release.

Android only installs an update when it is signed with the same key as the installed app. Create a key once, keep a backup, and add it to the repository's Actions secrets:

```bash
keytool -genkeypair -keystore airdive.jks -alias airdive -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 airdive.jks   # value for AIRDIVE_KEYSTORE_BASE64
```

Secrets: `AIRDIVE_KEYSTORE_BASE64`, `AIRDIVE_KEYSTORE_PASSWORD`, `AIRDIVE_KEY_ALIAS` (`airdive`), `AIRDIVE_KEY_PASSWORD`.

Without them the release falls back to a throwaway debug key, and users have to uninstall the old version before installing the new one.
