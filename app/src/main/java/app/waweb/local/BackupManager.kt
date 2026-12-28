package app.waweb.local

import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mirrors ClawLink's local data (message database, settings, media and sticker
 * backup) to the shared, reinstall-safe Android media folder:
 *
 *   /storage/emulated/0/Android/media/app.waweb.local/ClawLink
 *
 * Android keeps Android/media/<package> when an app is uninstalled (Android
 * 11+), so a fresh install can restore messages, stickers and settings without
 * root or broad storage permissions. Restore only runs when the app has no
 * local database yet, so normal updates never overwrite newer local data.
 */
class BackupManager(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ClawLinkBackup").apply { isDaemon = true }
    }
    private val pending = AtomicBoolean(false)
    private val debounce = Runnable { enqueueNow() }
    private val prefs = context.getSharedPreferences("clawlink_backup", Context.MODE_PRIVATE)

    /** Chromium/WebView profile that holds the real WhatsApp Web credentials (IndexedDB + cookies). */
    private fun webViewProfileDir(): File = File(context.applicationInfo.dataDir, "app_webview/Default")

    fun backupDir(): File {
        val primary = File(Environment.getExternalStorageDirectory(), "Android/media/${context.packageName}/ClawLink")
        if (ensureDir(primary)) return primary
        // Some OEMs block Android/media until first unlock; app-specific external
        // storage is a best-effort fallback (survives updates, not uninstall).
        val fallback = File(context.getExternalFilesDir(null) ?: context.filesDir, "ClawLink")
        ensureDir(fallback)
        return fallback
    }

    private fun ensureDir(dir: File): Boolean = try {
        if (!dir.exists()) dir.mkdirs()
        dir.isDirectory && dir.canWrite()
    } catch (_: Exception) { false }

    /** Debounced background backup after messages/settings change. */
    fun requestBackup(reason: String = "") {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            main.removeCallbacks(debounce)
            main.postDelayed(debounce, 4_000)
        } else {
            enqueueNow()
        }
    }

    private fun enqueueNow() {
        if (!pending.compareAndSet(false, true)) return
        runCatching {
            io.execute {
                try {
                    backupNowInternal()
                } catch (t: Throwable) {
                    Log.w(TAG, "Backup failed: ${t.javaClass.simpleName}")
                } finally {
                    pending.set(false)
                }
            }
        }.onFailure { pending.set(false) }
    }

    /** Runs an immediate backup on the backup thread. */
    fun backupNow() {
        runCatching { io.execute { runCatching { backupNowInternal(forceWebView = true) } } }
    }

    private fun backupNowInternal(forceWebView: Boolean = false): Boolean {
        val root = backupDir()
        val dbDir = context.getDatabasePath("clawlink.db").parentFile ?: return false
        val dbFile = File(dbDir, "clawlink.db")
        if (!dbFile.exists()) return false
        // Flush WAL into the main file so a single file copy is consistent.
        runCatching {
            val helper = (context.applicationContext as? ClawLinkApplication)?.store
            helper?.checkpoint()
        }
        val dbBackup = File(root, "databases")
        ensureDir(dbBackup)
        for (name in listOf("clawlink.db", "clawlink.db-wal", "clawlink.db-shm")) {
            val src = File(dbDir, name)
            if (!src.exists()) {
                if (name != "clawlink.db") File(dbBackup, name).delete()
                continue
            }
            copyAtomically(src, File(dbBackup, name))
        }
        // Settings and small preference files. Skip the keystore-encrypted key
        // file: Android Keystore keys do not survive uninstall so it cannot be
        // decrypted after a reinstall.
        val prefsBackup = File(root, "shared_prefs")
        ensureDir(prefsBackup)
        File(context.applicationInfo.dataDir, "shared_prefs").listFiles()?.forEach { src ->
            if (src.isFile && src.name.endsWith(".xml") && src.name != "clawlink_secure.xml" && src.name != "clawlink_backup.xml") {
                copyIfChanged(src, File(prefsBackup, src.name))
            }
        }
        // App files: downloaded media, custom profile pictures, sticker backups.
        // Stored in the user-accessible media/ subfolder.
        val filesBackup = File(root, "media")
        ensureDir(filesBackup)
        copyTree(context.filesDir, filesBackup)
        // Visible, unencrypted session cache (cookies + marker) in cache/.
        val cacheDir = File(root, "cache")
        ensureDir(cacheDir)
        File(root, "messages").mkdirs()
        // Older builds wrote a duplicate cookie file at the root; keep everything under cache/.
        runCatching { File(root, "cookies.txt").delete() }
        runCatching { CookieManager.getInstance().flush() }
        backupCookies(File(cacheDir, "cookies.txt"))
        // Snapshot the Chromium profile (cookies, IndexedDB, local storage). WhatsApp Web keeps
        // its linked-device credentials in IndexedDB, so cookies alone cannot restore a login.
        val nowMs = System.currentTimeMillis()
        val lastWebView = prefs.getLong("lastWebViewBackupAt", 0L)
        val webViewDir = File(cacheDir, "webview")
        if (forceWebView || !webViewDir.isDirectory || nowMs - lastWebView > WEBVIEW_BACKUP_INTERVAL_MS) {
            if (backupWebViewData(cacheDir)) prefs.edit().putLong("lastWebViewBackupAt", nowMs).apply()
        }
        val session = context.getSharedPreferences("clawlink_session", Context.MODE_PRIVATE)
        val sessionJson = JSONObject()
            .put("hasSession", session.getBoolean("hasSession", false))
            .put("lastConnectedAt", session.getLong("lastConnectedAt", 0L))
            .put("sessionMeta", session.getString("sessionMeta", ""))
            .put("cookies", File(cacheDir, "cookies.txt").isFile)
            .put("webview", webViewDir.isDirectory)
            .put("updatedAt", System.currentTimeMillis())
        runCatching { File(cacheDir, "session.json").writeText(sessionJson.toString()) }
        val manifest = JSONObject()
            .put("version", BuildConfig.VERSION_NAME)
            .put("updatedAt", System.currentTimeMillis())
            .put("path", root.absolutePath)
            .put("folders", org.json.JSONArray(listOf("media", "cache", "messages")))
        runCatching { File(root, "manifest.json").writeText(manifest.toString()) }
        prefs.edit().putLong("lastBackupAt", System.currentTimeMillis()).putString("lastPath", root.absolutePath).apply()
        return true
    }

    /**
     * Copies the WebView profile into cache/webview via a staging folder. Cache-only Chromium
     * folders are skipped; cookies, IndexedDB, local/session storage and preferences are kept.
     */
    private fun backupWebViewData(cacheDir: File): Boolean {
        return try {
            val src = webViewProfileDir()
            if (!src.isDirectory) return false
            val staging = File(cacheDir, "webview.tmp")
            val target = File(cacheDir, "webview")
            val old = File(cacheDir, "webview.old")
            staging.deleteRecursively(); old.deleteRecursively()
            ensureDir(staging)
            var copied = 0
            src.listFiles()?.forEach { entry ->
                if (entry.name in WEBVIEW_SKIP_NAMES || entry.name.endsWith(".lock")) return@forEach
                val dest = File(staging, entry.name)
                copied += if (entry.isDirectory) copyTreeRaw(entry, dest) else if (copyIfChanged(entry, dest)) 1 else 0
            }
            if (copied == 0) { staging.deleteRecursively(); return false }
            if (target.exists() && !target.renameTo(old)) target.deleteRecursively()
            if (!staging.renameTo(target)) {
                target.deleteRecursively()
                copyTreeRaw(staging, target)
                staging.deleteRecursively()
            }
            old.deleteRecursively()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "WebView profile backup failed: ${t.javaClass.simpleName}")
            false
        }
    }

    /** Copies the WebView profile (storage tree) without filtering nested paths. */
    private fun copyTreeRaw(src: File, dst: File): Int {
        var count = 0
        val srcPath = src.absolutePath
        src.walkTopDown().forEach { file ->
            val rel = file.absolutePath.removePrefix(srcPath).trimStart(File.separatorChar)
            if (rel.isEmpty()) return@forEach
            if (rel.endsWith(".lock")) return@forEach
            val target = File(dst, rel)
            if (file.isDirectory) ensureDir(target)
            else if (file.isFile) {
                ensureDir(target.parentFile!!)
                if (copyIfChanged(file, target)) count++
            }
        }
        return count
    }

    /**
     * Restores the saved WebView profile on a fresh install before the engine creates its
     * WebView. Only runs when the local profile has no usable session data yet.
     */
    private fun restoreWebViewData(root: File): Int {
        return try {
            val src = File(root, "cache/webview")
            if (!src.isDirectory) return 0
            val target = webViewProfileDir()
            val localCookies = File(target, "Cookies")
            val localIdb = File(target, "IndexedDB")
            val hasLocalSession = (localCookies.isFile && localCookies.length() > 0L) || (localIdb.isDirectory && (localIdb.list()?.isNotEmpty() == true))
            if (hasLocalSession) return 0
            target.deleteRecursively()
            ensureDir(target)
            val copied = copyTreeRaw(src, target)
            Log.i(TAG, "Restored WebView session profile ($copied files)")
            copied
        } catch (t: Throwable) {
            Log.w(TAG, "WebView profile restore failed: ${t.javaClass.simpleName}")
            0
        }
    }

    private fun backupCookies(target: File) {
        runCatching {
            val cookies = CookieManager.getInstance().getCookie("https://web.whatsapp.com") ?: return
            if (cookies.isNotBlank()) {
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeText(cookies)
                tmp.renameTo(target)
            }
        }
    }

    fun restoreCookiesIfNeeded() {
        val root = backupDir()
        val file = File(root, "cache/cookies.txt").takeIf { it.isFile && it.length() > 0L } ?: File(root, "cookies.txt")
        if (!file.isFile) return
        val raw = runCatching { file.readText() }.getOrNull().orEmpty()
        if (raw.isBlank()) return
        runCatching {
            val manager = CookieManager.getInstance()
            manager.setAcceptCookie(true)
            raw.split(';').forEach { part ->
                val cookie = part.trim()
                if (cookie.contains('=')) manager.setCookie("https://web.whatsapp.com", cookie)
            }
            manager.flush()
        }
    }

    /** JSON for the settings UI. */
    fun statusJson(): JSONObject {
        val root = backupDir()
        val dbBackup = File(root, "databases/clawlink.db")
        val hasBackup = dbBackup.isFile && dbBackup.length() > 0
        var size = 0L
        var count = 0
        runCatching {
            root.walkTopDown().forEach { f ->
                if (f.isFile) { size += f.length(); count++ }
            }
        }
        return JSONObject()
            .put("path", root.absolutePath)
            .put("hasBackup", hasBackup)
            .put("backupSize", size)
            .put("backupFiles", count)
            .put("lastBackupAt", prefs.getLong("lastBackupAt", if (hasBackup) dbBackup.lastModified() else 0L))
    }

    /** Manual restore from the settings UI. Local DB is replaced; app must be reloaded. */
    fun restoreNow(): JSONObject {
        return try {
            val copied = restoreFromBackup(force = true)
            JSONObject().put("ok", copied > 0).put("files", copied).put("path", backupDir().absolutePath)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Restore failed")
        }
    }

    // ---------- internal copy helpers ----------

    private fun copyTree(src: File, dst: File): Int {
        var count = 0
        val srcPath = src.absolutePath
        src.walkTopDown().forEach { file ->
            val rel = file.absolutePath.removePrefix(srcPath).trimStart(File.separatorChar)
            if (rel.isEmpty()) return@forEach
            // Skip transient caches and lock files.
            if (rel.contains("cache") || rel.endsWith(".lock")) return@forEach
            val target = File(dst, rel)
            if (file.isDirectory) {
                ensureDir(target)
            } else if (file.isFile) {
                ensureDir(target.parentFile!!)
                if (copyIfChanged(file, target)) count++
            }
        }
        return count
    }

    private fun copyAtomically(src: File, dst: File) {
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        FileInputStream(src).use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
        }
        if (dst.exists()) dst.delete()
        if (!tmp.renameTo(dst)) {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
        }
    }

    private fun copyIfChanged(src: File, dst: File): Boolean {
        return try {
            if (dst.isFile && dst.length() == src.length() && dst.lastModified() >= src.lastModified()) return false
            copyAtomically(src, dst)
            true
        } catch (_: Exception) { false }
    }

    /**
     * Called once on app start. Restores only when local app data is missing
     * (fresh reinstall) unless [force] is set from the settings UI.
     */
    private fun restoreFromBackup(force: Boolean): Int {
        val root = backupDir()
        val backupDb = File(root, "databases/clawlink.db")
        if (!backupDb.isFile || backupDb.length() == 0L) return 0
        val dbDir = context.getDatabasePath("clawlink.db").parentFile ?: return 0
        val localDb = File(dbDir, "clawlink.db")
        if (!force && localDb.exists() && localDb.length() > 0L) return 0
        var copied = 0
        ensureDir(dbDir)
        // Remove any local sidecar files so restored DB is authoritative.
        File(dbDir, "clawlink.db-wal").delete()
        File(dbDir, "clawlink.db-shm").delete()
        // Database file (and sidecars if present).
        File(root, "databases").listFiles()?.forEach { src ->
            if (src.isFile && (src.name == "clawlink.db" || src.name == "clawlink.db-wal" || src.name == "clawlink.db-shm")) {
                copyAtomically(src, File(dbDir, src.name)); copied++
            }
        }
        // Shared preferences copied before SettingsStore/ChatStore lazily open.
        val localPrefs = File(context.applicationInfo.dataDir, "shared_prefs")
        ensureDir(localPrefs)
        File(root, "shared_prefs").listFiles()?.forEach { src ->
            if (src.isFile && src.name.endsWith(".xml")) {
                copyAtomically(src, File(localPrefs, src.name)); copied++
            }
        }
        // Files (media/custom avatars/sticker backup).
        val filesRoot = File(root, "media").takeIf { it.isDirectory } ?: File(root, "files")
        if (filesRoot.isDirectory) copied += copyTree(filesRoot, context.filesDir)
        restoreCookiesIfNeeded()
        return copied
    }

    /** Removes the persisted session snapshot (used on logout/expired session). */
    fun clearSessionCache() {
        runCatching {
            val root = backupDir()
            File(root, "cache/cookies.txt").delete()
            File(root, "cache/session.json").delete()
            File(root, "cache/webview").deleteRecursively()
            File(root, "cache/webview.tmp").deleteRecursively()
            File(root, "cache/webview.old").deleteRecursively()
            File(root, "cookies.txt").delete()
            prefs.edit().remove("lastWebViewBackupAt").apply()
        }
    }

    /** Deletes everything ClawLink mirrored to Android/media (clear-data button only). */
    fun clearLocalData(): Boolean {
        return try {
            val root = backupDir()
            root.listFiles()?.forEach { child -> runCatching { child.deleteRecursively() } }
            prefs.edit().remove("lastBackupAt").apply()
            true
        } catch (_: Exception) { false }
    }

    companion object {
        private const val TAG = "ClawLinkBackup"

        /** Runs synchronously during Application.onCreate before data stores open. */
        fun restoreIfNeeded(context: Context) {
            try {
                val manager = BackupManager(context.applicationContext)
                val root = manager.backupDir()
                manager.restoreWebViewData(root)
                val before = File(context.getDatabasePath("clawlink.db").parentFile, "clawlink.db")
                if (!before.exists() || before.length() == 0L) {
                    manager.restoreFromBackup(force = false)
                    Log.i(TAG, "Restore pass complete on fresh install")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Restore skipped: ${t.javaClass.simpleName}")
            }
        }

        private const val WEBVIEW_BACKUP_INTERVAL_MS = 180_000L
        private val WEBVIEW_SKIP_NAMES = setOf(
            "Cache", "Code Cache", "GPUCache", "GrShaderCache", "ShaderCache",
            "DawnGraphiteCache", "DawnWebGPUCache", "blob_storage", "Crashpad",
            "component_crx_cache", "extensions_crx_cache", "VideoDecodeStats",
        )
    }
}

/** Helper for tests and UI-free code that needs the canonical backup path. */
fun backupRootFor(context: Context): File =
    File(Environment.getExternalStorageDirectory(), "Android/media/${context.packageName}/ClawLink")
