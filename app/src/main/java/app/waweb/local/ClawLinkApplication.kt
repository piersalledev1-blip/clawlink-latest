package app.waweb.local

import android.app.Application
import android.util.Log

class ClawLinkApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Restore Android/media backup before any store or WebView opens. On a
        // normal update the local database already exists, so nothing is replaced.
        try {
            BackupManager.restoreIfNeeded(this)
        } catch (t: Throwable) {
            Log.w("ClawLinkBackup", "Restore on start failed: ${t.javaClass.simpleName}")
        }
    }

    val settings: SettingsStore by lazy { SettingsStore(this) }
    val store: ChatStore by lazy { ChatStore(this) }
    val sounds: SoundPlayer by lazy { SoundPlayer(this) }
    val attention: AttentionAlerts by lazy { AttentionAlerts(this) }
    val engine: WhatsAppEngine by lazy { WhatsAppEngine(this) }
    val archive: SyncArchive by lazy { SyncArchive(this) }
    val backup: BackupManager by lazy { BackupManager(this) }
    val notion: NotionSync by lazy { NotionSync(this) }
}
