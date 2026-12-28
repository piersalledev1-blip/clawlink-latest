# ClawLink WA 4.0 Pro — finish this branch

Already on `v4.0-pro`:
- `app/build.gradle.kts` — versionCode 40, versionName 4.0, R8 minify + shrink for release
- `app/proguard-rules.pro` — keep JavascriptInterface, AppBridge, AvatarStore, AppEvents
- `app/src/main/java/app/waweb/local/AvatarStore.kt` — disk-backed compressed avatars

## Apply the rest (one command from your machine)

The remaining sources are large for the API path used to seed this branch. On any machine with git:

```bash
git clone -b v4.0-pro https://github.com/piersalledev1-blip/clawlink-latest.git
cd clawlink-latest

# If you have the 4.0 tree (unzip of clawlink-v4.0-pro):
# SRC=/path/to/clawlink-latest-main
# cp "$SRC"/app/src/main/java/app/waweb/local/{AppBridge,ChatStore,MainActivity,WhatsAppEngine,Llm,NotionSync}.kt app/src/main/java/app/waweb/local/
# cp "$SRC"/app/src/main/assets/app/{app.js,app.css,index.html} app/src/main/assets/app/
# cp "$SRC"/README.md .

git add -A
git commit -m "V4.0 Pro: async bridge, ChatStore indexes, non-blocking delays, UI"
git push origin v4.0-pro
```

Then open a PR: https://github.com/piersalledev1-blip/clawlink-latest/compare/main...v4.0-pro

## What 4.0 changes (summary)

1. **AvatarStore** — resize ≤128px JPEG, store under filesDir/avatars, serve via /avatars/ asset loader
2. **Async messages** — requestMessagesAsync + messagesResult events (no bridge freeze on big groups)
3. **Handler delays** — no Thread.sleep on AI/reply worker pools
4. **ChatStore** — avatar persist via AvatarStore, composite index, DB v14, capped sender avatars
5. **MainActivity** — AvatarPathHandler for WebViewAssetLoader
6. **Release** — R8 + ProGuard; version 4.0 / code 40
