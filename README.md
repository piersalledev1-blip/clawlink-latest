# ClawLink WA 4.0 (branch `v4.0-pro`)

Android WhatsApp Web wrapper with AI replies, archive, TTS, Notion/Obsidian sync, native UI.

**This branch is the 4.0 Pro upgrade.** See [APPLY-V4.md](APPLY-V4.md) if some large source files still need to be copied onto the branch from the full 4.0 tree.

- Package: `app.waweb.local`
- Version: **4.0** (versionCode 40)
- minSdk 26 / targetSdk 35
- License: Apache-2.0

## 4.0 highlights

- File-backed compressed avatars (`AvatarStore`)
- Async message loading (`requestMessagesAsync` / `messagesResult`)
- Non-blocking typing delays (`Handler.postDelayed`)
- Faster message pagination index
- R8 minify for release builds

## Build

```bash
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Not affiliated with WhatsApp or Meta.
