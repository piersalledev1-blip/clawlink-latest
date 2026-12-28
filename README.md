# ClawLink WA

Android app that keeps a WhatsApp Web session alive on your own phone and adds optional, carefully scoped AI replies, local archiving, text-to-speech read-aloud, Notion/Obsidian sync, and a native chat UI.

- **Package:** `app.waweb.local`
- **Current version:** V3.84 (`versionCode` 26, `versionName` "3.84") — Android 8.0+ (minSdk 26), targets Android 15 (compileSdk/targetSdk 35)
- **Stack:** Kotlin + Android SDK + WebView; the UI is plain offline HTML/CSS/JS (no framework, no remote backend)
- **License:** Apache-2.0 (see [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md))

ClawLink WA is an independent project and is not affiliated with or endorsed by WhatsApp, Meta, or the whatsapp-web.js maintainers.

## Features

- **One persistent WhatsApp session.** A single app-scoped WebView lives in the `Application`, owned by `WhatsAppEngine`, so rotating the screen, switching apps, or reopening the UI keeps the same session.
- **No infinite loading without a session.** The engine only starts when a real saved session exists; otherwise the WhatsApp tab shows `NOT LINKED` and offers QR-code or phone-number pairing in-app.
- **Session persistence and backup.** The Chromium WebView profile (cookies, IndexedDB, local storage, preferences) plus the local SQLite store, settings, and archives are snapshotted automatically to the accessible ClawLink folder at `Android/media/app.waweb.local/ClawLink/`:
  - `media/` — archived media
  - `cache/` — session/cookies and `cache/webview/` profile snapshot used to restore login after reinstall
  - `messages/` — live local message archive
  On a fresh install the app restores this data before creating its WebView. Only the in-app **Clear ClawLink local data** action deletes it.
- **Local archive sync.** On by default; incoming messages are written directly to the accessible `messages/` tree as Markdown in the existing folder layout (Personal Chats / Groups / Channels → year → month → day).
- **AI automation with guardrails.** Optional auto-reply uses a pure Kotlin `ReplyPolicy`: master switch, quiet hours (with wrap-around), per-chat `NEVER`/`ALWAYS` overrides, and direct/group scopes. API keys are encrypted with Android Keystore and never returned to the WebView. Any OpenAI-compatible chat-completions endpoint can be configured.
- **Read-aloud (TTS).** A global switch reads incoming messages aloud; per-chat voice buttons can disable or enable individual chats without affecting others. Stickers are skipped, emojis are stripped from spoken sender names, and per-chat/global state persists across restarts.
- **Stories.** Thin story ring in the chat list; tapping opens a WhatsApp-like story viewer with next/previous navigation across contacts.
- **View-once messages.** Clearly labelled as view-once and never downloaded or rendered inside ClawLink; tapping asks the user to open the real WhatsApp app, which the app launches directly.
- **Notion sync.** Archives chats as Notion pages in the same hierarchy as the local archive: `ClawLink Chats → Personal Chats / Groups → contact → year → month → day`, with `[HH:mm] Sender: message` blocks. Supports Notion OAuth with your own integration credentials or a pasted integration token. Notion OAuth requires a registered public integration; no client secret is embedded in this repository or the APK.
- **Obsidian sync.** Two modes: Local REST API (base URL + API key) or MCP (server URL, browser authorization, server password), with configurable archive rules and timing.
- **Native chat UI.** Chats, message history, search, filters, per-chat AI controls, AI assistant, media, emoji/GIF/sticker picker, themes and wallpapers. Responsive layout with a glassmorphic bottom navigation dock on phones.

## Project layout

```
app/src/main/
├── AndroidManifest.xml              permissions, launcher, service, boot receiver, OAuth callback
├── assets/
│   ├── wa_boot.js                   injected into WhatsApp Web: chat/message hooks, send bridge
│   ├── wa_utils.js                  whatsapp-web.js helper layer wrapped for WebView
│   └── app/                         native UI (index.html, app.css, app.js, sounds, media)
├── java/app/waweb/local/
│   ├── ClawLinkApplication.kt       owns engine, stores, sounds; restores backup on startup
│   ├── MainActivity.kt              hosts the native UI, WebView attach, OAuth callback
│   ├── WhatsAppEngine.kt            persistent WebView, lifecycle, reconnect, ingest, sends
│   ├── AppBridge.kt                 @JavascriptInterface API exposed to the UI
│   ├── AppSettings.kt               persisted settings model and SettingsStore
│   ├── ChatStore.kt                 SQLite chats, messages, assistant, per-chat settings
│   ├── BackupManager.kt             backup/restore of store, prefs, cookies, WebView profile
│   ├── SyncArchive.kt / ArchiveFormat.kt   local + external archive writers
│   ├── NotionSync.kt                Notion OAuth/token config and hierarchical sync
│   ├── ObsidianMcp.kt / ObsidianKeyStore.kt   Obsidian REST/MCP client and key storage
│   ├── NarrationService.kt          read-aloud TTS with per-chat overrides
│   ├── ReplyPolicy.kt               pure automation decision + quiet-hours logic
│   ├── AttentionAlerts.kt / AttentionAnalyzer.kt   notification/mention attention logic
│   ├── Llm.kt                       OpenAI-compatible HTTP client
│   ├── SecureKeyStore.kt            Keystore AES-GCM storage for API keys/tokens
│   ├── SessionRetentionPolicy.kt    decides when a stored session is really logged out
│   ├── SessionService.kt            foreground service keeping the session alive
│   └── SoundPlayer.kt               ring/sent tones + vibration
└── res/                             theme, colors, adaptive launcher icons
app/src/test/                        JVM unit tests (policy, archive paths, settings, merge, attention)
licenses/                            third-party license texts
```

## Build from source

Requirements: JDK 17 and Android SDK with platform 35 and build-tools installed.

1. Create `local.properties` in the project root (gitignored):

   ```properties
   sdk.dir=/path/to/Android/Sdk
   ```

2. Run the tests and build the debug APK:

   ```bash
   ./gradlew :app:testDebugUnitTest :app:assembleDebug
   ```

   Output: `app/build/outputs/apk/debug/app-debug.apk`

The V3.84 source passes 45 JVM unit tests with 0 failures.

Optional: the GIF picker's GIPHY key is injected from a local-only file, `app/src/main/assets/app/giphy-config.local.js` (gitignored, not included here). The app works without it.

## Browser preview of the UI

The UI is plain static files and can be inspected without a device:

```bash
python3 -m http.server 4173 --bind 127.0.0.1 \
  --directory app/src/main/assets/app
```

Open `http://127.0.0.1:4173/index.html`. Without `window.ClawLink` the app runs in **Demo** mode (sample conversations and preview settings in `localStorage`); it cannot connect to WhatsApp or make real AI calls outside the Android app.

## First run on a phone

1. Install the debug APK on the phone.
2. Open ClawLink → WhatsApp tab → pair with QR code or the phone-number pairing flow.
3. Once paired, chats and messages sync into the native tabs and the local archive folder.
4. Settings → AI provider: enter an API key, endpoint and model, then press **Test AI**.
5. Settings → Automation: enable auto-reply and configure scopes, quiet hours and per-chat overrides.
6. Enable read-aloud, Notion, Obsidian or local sync from Settings as needed.

Do not install, pair, or send from any account without the account owner's explicit approval.

## Known limitations

- WhatsApp Web DOM internals (`wa_boot.js` hooks) are unofficial and can break when WhatsApp ships a major web change. The adapter is isolated in one injected file with guarded feature detection, but it is not guaranteed against upstream changes.
- Phone reliability (aggressive OEM battery killers, Doze) varies. The app mitigates with a foreground service, optional wake lock and boot receiver, but cannot guarantee indefinite background uptime on every device.
- True credential-free one-click Notion OAuth is not possible without a registered public Notion integration and client secret; this repo never embeds secrets. Use your own integration credentials or a pasted integration token.
- Uninstall/reinstall auto-login depends on Android keeping the app's accessible `Android/media/app.waweb.local/ClawLink` folder on the device; the WebView profile is restored from `cache/webview/` on next launch.
- The app depends on WhatsApp Web's own terms and behavior. Use it with your own account and at your own risk.
- Only debug builds are configured in this repository; release signing is not included.

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
