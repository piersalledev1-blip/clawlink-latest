package app.waweb.local

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Notion OAuth + chat archive sync.
 *
 * OAuth is implemented as a standard authorization-code flow:
 *   https://api.notion.com/v1/oauth/authorize?...&redirect_uri=clawlink://notion-oauth
 * The public integration's Client ID and Client Secret are entered by the user
 * in Settings → Sync (they can also paste an internal integration token).
 *
 * Synced structure under the chosen parent page mirrors the local archive:
 *   ClawLink Chats
 *     └─ Personal Chats | Groups
 *          └─ Contact name
 *               └─ 2026
 *                    └─ December 2026
 *                         └─ 27 December 2026
 *                              └─ [14:05] Sender: message text
 */
class NotionSync(private val context: Context) {
    private val prefs = context.getSharedPreferences("clawlink_notion", Context.MODE_PRIVATE)
    private val app by lazy { context.applicationContext as ClawLinkApplication }
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "ClawLinkNotion").apply { isDaemon = true } }
    private val syncing = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingAuto: Runnable? = null

    companion object {
        const val REDIRECT_URI = "clawlink://notion-oauth"
        private const val AUTH_URL = "https://api.notion.com/v1/oauth/authorize"
        private const val TOKEN_URL = "https://api.notion.com/v1/oauth/token"
        private const val API_ROOT = "https://api.notion.com/v1"
        private const val NOTION_VERSION = "2022-06-28"
        private const val TAG = "ClawLinkNotion"
    }

    // ---------- configuration / OAuth state ----------

    fun clientId(): String = prefs.getString("clientId", "").orEmpty()
    fun clientSecret(): String = prefs.getString("clientSecret", "").orEmpty()
    fun accessToken(): String = prefs.getString("accessToken", "").orEmpty()
    fun parentPageId(): String = prefs.getString("parentPageId", "").orEmpty()
    private fun rootPageId(): String = prefs.getString("rootPageId", "").orEmpty()
    private fun workspaceName(): String = prefs.getString("workspaceName", "").orEmpty()
    fun autoSyncEnabled(): Boolean = prefs.getBoolean("autoSync", false)
    /** 0 = shortly after every message; otherwise minimum interval in seconds between automatic syncs. */
    fun autoSyncIntervalSec(): Int = prefs.getInt("intervalSec", 0).coerceIn(0, 86400)
    fun isConnected(): Boolean = accessToken().isNotBlank()
    fun isConfigured(): Boolean = accessToken().isNotBlank() && parentPageId().isNotBlank()

    fun saveConfig(clientId: String, clientSecret: String, parentPage: String, autoSync: Boolean, token: String? = null, intervalSec: Int? = null): JSONObject {
        val oldParent = parentPageId()
        val cleanedId = clientId.trim()
        val cleanedSecret = clientSecret.trim()
        val normalizedParent = normalizePageId(parentPage)
        if (parentPage.isNotBlank() && normalizedParent.isBlank()) {
            return JSONObject().put("ok", false).put("error", "That parent page link or ID is not valid.")
        }
        val editor = prefs.edit()
            .putString("clientId", cleanedId.take(200))
            .putString("clientSecret", cleanedSecret.take(200))
            .putString("parentPageId", normalizedParent)
            .putBoolean("autoSync", autoSync)
        if (intervalSec != null) editor.putInt("intervalSec", intervalSec.coerceIn(0, 86400))
        if (token != null) {
            editor.putString("accessToken", token.trim().take(500))
            editor.putString("workspaceName", if (token.isNotBlank()) "Manual token" else "")
        }
        if (normalizedParent != oldParent && normalizedParent.isNotBlank()) {
            // New parent page: create a fresh root page on next sync.
            editor.putString("rootPageId", "")
            prefs.edit().remove("category:Personal Chats").remove("category:Groups").apply()
        }
        editor.apply()
        return JSONObject().put("ok", true).put("parentPageId", normalizedParent)
    }

    fun disconnect() {
        prefs.edit().remove("accessToken").remove("workspaceName").remove("rootPageId").apply()
        emitStatus("idle", "Notion disconnected")
    }

    fun buildAuthorizeIntent(): Intent? {
        val id = clientId()
        if (id.isBlank()) return null
        val state = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString("oauthState", state).apply()
        val url = "$AUTH_URL?client_id=${Uri.encode(id)}&response_type=code&owner=user" +
            "&redirect_uri=${Uri.encode(REDIRECT_URI)}&state=${Uri.encode(state)}"
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Handles clawlink://notion-oauth?code=...&state=... from MainActivity. */
    fun handleOAuthCallback(data: Uri?) {
        if (data == null) return
        val error = data.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            emitStatus("error", data.getQueryParameter("error_description") ?: error)
            return
        }
        val code = data.getQueryParameter("code").orEmpty()
        val state = data.getQueryParameter("state").orEmpty()
        val expected = prefs.getString("oauthState", "").orEmpty()
        if (code.isBlank()) { emitStatus("error", "Notion did not return an authorization code."); return }
        if (expected.isNotBlank() && state != expected) { emitStatus("error", "Notion sign-in state did not match. Try again."); return }
        val id = clientId(); val secret = clientSecret()
        if (id.isBlank() || secret.isBlank()) { emitStatus("error", "Add the Notion Client ID and Client Secret in Settings → Sync first."); return }
        emitStatus("connecting", "Exchanging Notion authorization code…")
        io.execute {
            try {
                val basic = Base64.encodeToString("$id:$secret".toByteArray(), Base64.NO_WRAP)
                val body = JSONObject()
                    .put("grant_type", "authorization_code")
                    .put("code", code)
                    .put("redirect_uri", REDIRECT_URI)
                val response = rawRequest("POST", TOKEN_URL, body.toString(), mapOf("Authorization" to "Basic $basic"))
                val token = response.optString("access_token")
                if (token.isBlank()) throw IllegalStateException(response.optString("error_description").ifBlank { "Notion token exchange failed." })
                val workspace = response.optJSONObject("workspace_name")?.toString()
                    ?: response.optString("workspace_name")
                prefs.edit()
                    .putString("accessToken", token.take(600))
                    .putString("workspaceName", workspace.take(160))
                    .remove("oauthState")
                    .apply()
                emitStatus("connected", "Connected to Notion${if (workspace.isNotBlank()) " · $workspace" else ""}")
            } catch (t: Throwable) {
                emitStatus("error", t.message ?: "Notion sign-in failed")
            }
        }
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("connected", isConnected())
        .put("configured", isConfigured())
        .put("oauthClientSet", clientId().isNotBlank() && clientSecret().isNotBlank())
        .put("clientId", clientId())
        .put("hasClientSecret", clientSecret().isNotBlank())
        .put("parentPage", parentPageId())
        .put("rootPage", rootPageId())
        .put("workspace", workspaceName())
        .put("autoSync", autoSyncEnabled())
        .put("intervalSec", autoSyncIntervalSec())
        .put("syncing", syncing.get())
        .put("lastSyncAt", prefs.getLong("lastSyncAt", 0L))
        .put("lastSummary", prefs.getString("lastSummary", ""))
        .put("redirectUri", REDIRECT_URI)

    private fun emitStatus(status: String, message: String, extra: JSONObject? = null) {
        val payload = JSONObject().put("status", status).put("message", message).put("state", statusJson())
        extra?.let { payload.put("progress", it) }
        AppEvents.emit("notion", payload)
    }

    // ---------- sync ----------

    fun requestAutoSync() {
        if (!isConfigured() || !autoSyncEnabled() || syncing.get()) return
        main.post {
            val intervalMs = autoSyncIntervalSec() * 1000L
            if (intervalMs > 0L && pendingAuto != null) return@post
            pendingAuto?.let { main.removeCallbacks(it) }
            val task = Runnable {
                pendingAuto = null
                syncNow()
            }
            pendingAuto = task
            main.postDelayed(task, if (intervalMs > 0L) intervalMs else 20_000L)
        }
    }

    fun cancel() { cancelled.set(true) }

    fun syncNow(): Boolean {
        if (!isConfigured()) {
            emitStatus("error", "Connect Notion, add your access token, and paste a parent page link first.")
            return false
        }
        if (!syncing.compareAndSet(false, true)) return false
        cancelled.set(false)
        io.execute {
            try {
                val token = accessToken()
                emitStatus("syncing", "Preparing Notion workspace…")
                val parent = parentPageId()
                var root = rootPageId()
                if (root.isBlank()) {
                    val created = createPage(token, parent, "ClawLink Chats", "📱")
                    root = created
                    prefs.edit().putString("rootPageId", root).apply()
                }
                val chats = app.store.chatsForNotion(250)
                var messagesSynced = 0
                var pagesTouched = 0
                var failed = 0
                for ((index, chat) in chats.withIndex()) {
                    if (cancelled.get()) break
                    val chatId = chat.optString("id")
                    val chatName = chat.optString("name").ifBlank { chatId.substringBefore("@") }
                    emitStatus("syncing", "Syncing ${index + 1}/${chats.size} · $chatName", JSONObject()
                        .put("chat", chatName).put("done", index).put("total", chats.size).put("messages", messagesSynced))
                    try {
                        val mapping = app.store.notionMapping(chatId)
                        var chatPage = mapping.optString("pageId")
                        if (chatPage.isBlank()) {
                            val category = if (chatId.endsWith("@g.us")) "Groups" else "Personal Chats"
                            val categoryKey = "category:$category"
                            var categoryPage = prefs.getString(categoryKey, "").orEmpty()
                            if (categoryPage.isBlank()) {
                                categoryPage = createPage(token, root, category, if (category == "Groups") "👥" else "💬")
                                prefs.edit().putString(categoryKey, categoryPage).apply()
                            }
                            chatPage = createPage(token, categoryPage, sanitizeTitle(chatName), if (category == "Groups") "👥" else "💬")
                            app.store.setNotionMapping(chatId, chatPage, 0L)
                        }
                        var lastTs = mapping.optLong("lastTs", 0L)
                        var guard = 0
                        while (!cancelled.get() && guard < 50) {
                            guard++
                            val batch = app.store.messagesSince(chatId, lastTs, 200)
                            if (batch.isEmpty()) break
                            val groups = LinkedHashMap<String, MutableList<JSONObject>>()
                            for (msg in batch) {
                                val ts = msg.optLong("timestamp")
                                val cal = Calendar.getInstance().apply { timeInMillis = if (ts > 0) ts else System.currentTimeMillis() }
                                val year = cal.get(Calendar.YEAR).toString()
                                val month = cal.get(Calendar.MONTH) + 1
                                val key = "$year-$month"
                                groups.getOrPut(key) { mutableListOf() }.add(msg)
                            }
                            for ((key, msgs) in groups) {
                                val parts = key.split("-")
                                val year = parts[0]
                                val month = parts[1].toInt()
                                val yearPage = ensurePeriodPage(token, chatId, "year", year, chatPage, year, "📅")
                                val monthTitle = monthTitle(year.toInt(), month)
                                val monthKey = "$year-${month.toString().padStart(2, '0')}"
                                val monthPage = ensurePeriodPage(token, chatId, "month", monthKey, yearPage, monthTitle, "🗓️")
                                val byDay = LinkedHashMap<String, MutableList<JSONObject>>()
                                for (m in msgs) {
                                    val cal = Calendar.getInstance().apply { timeInMillis = m.optLong("timestamp").let { if (it > 0) it else System.currentTimeMillis() } }
                                    val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
                                    byDay.getOrPut(dayKey) { mutableListOf() }.add(m)
                                }
                                for ((dayKey, dayMsgs) in byDay) {
                                    val dayCal = Calendar.getInstance().apply {
                                        timeInMillis = dayMsgs.firstOrNull()?.optLong("timestamp")?.takeIf { it > 0 } ?: System.currentTimeMillis()
                                    }
                                    val dayTitle = SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(dayCal.time)
                                    val dayPage = ensurePeriodPage(token, chatId, "day", dayKey, monthPage, dayTitle, "📆")
                                    val blocks = JSONArray()
                                    for (m in dayMsgs) {
                                        val cal = Calendar.getInstance().apply { timeInMillis = m.optLong("timestamp").let { if (it > 0) it else System.currentTimeMillis() } }
                                        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(cal.time)
                                        val sender = if (m.optBoolean("fromMe")) "Me" else m.optString("sender").ifBlank { chatName }
                                        var text = m.optString("body").trim()
                                        val media = m.optString("mediaDesc").trim()
                                        if (text.isBlank() && media.isNotBlank()) text = "[$media]"
                                        else if (media.isNotBlank() && !text.contains(media)) text = "$text [$media]"
                                        if (text.isBlank()) continue
                                        if (text.length > 1900) text = text.take(1900) + "…"
                                        blocks.put(JSONObject()
                                            .put("object", "block").put("type", "paragraph")
                                            .put("paragraph", JSONObject().put("rich_text", JSONArray().put(
                                                JSONObject().put("type", "text").put("text", JSONObject().put("content", "[$time] $sender: $text"))
                                            ))))
                                    }
                                    if (blocks.length() > 0) appendBlocks(token, dayPage, blocks)
                                    pagesTouched++
                                }
                                messagesSynced += msgs.size
                            }
                            val maxTs = batch.maxOfOrNull { it.optLong("timestamp") } ?: lastTs
                            if (maxTs <= lastTs) break
                            lastTs = maxTs
                            app.store.setNotionMapping(chatId, chatPage, lastTs)
                            if (batch.size < 200) break
                        }
                    } catch (t: Throwable) {
                        failed++
                        Log.w(TAG, "Chat sync failed: ${t.javaClass.simpleName}")
                    }
                }
                val summary = "Synced $messagesSynced messages across ${chats.size - failed}/${chats.size} chats" +
                    (if (failed > 0) " · $failed failed" else "")
                prefs.edit().putLong("lastSyncAt", System.currentTimeMillis()).putString("lastSummary", summary).apply()
                emitStatus(if (cancelled.get()) "idle" else "done", if (cancelled.get()) "Notion sync stopped" else summary)
            } catch (t: Throwable) {
                Log.w(TAG, "Notion sync failed: ${t.message}")
                emitStatus("error", t.message ?: "Notion sync failed")
            } finally {
                syncing.set(false)
            }
        }
        return true
    }

    private fun ensurePeriodPage(token: String, chatId: String, kind: String, period: String, parent: String, title: String, icon: String): String {
        val existing = app.store.notionPeriodPage(chatId, kind, period)
        if (existing.isNotBlank()) return existing
        val page = createPage(token, parent, title, icon)
        app.store.setNotionPeriodPage(chatId, kind, period, page)
        return page
    }

    private fun createPage(token: String, parentId: String, title: String, icon: String): String {
        val body = JSONObject()
            .put("parent", JSONObject().put("page_id", parentId))
            .put("icon", JSONObject().put("type", "emoji").put("emoji", icon))
            .put("properties", JSONObject().put("title", JSONArray().put(
                JSONObject().put("type", "text").put("text", JSONObject().put("content", title.take(120)))
            )))
        val result = apiRequest(token, "POST", "$API_ROOT/pages", body.toString())
        val id = result.optString("id")
        if (id.isBlank()) throw IllegalStateException(result.optString("message").ifBlank { "Notion did not create the page." })
        return id
    }

    private fun appendBlocks(token: String, pageId: String, blocks: JSONArray) {
        var index = 0
        while (index < blocks.length()) {
            val chunk = JSONArray()
            var end = index
            while (end < blocks.length() && end < index + 90) {
                chunk.put(blocks.get(end)); end++
            }
            val body = JSONObject().put("children", chunk)
            apiRequest(token, "PATCH", "$API_ROOT/blocks/$pageId/children", body.toString())
            index = end
        }
    }

    private fun apiRequest(token: String, method: String, url: String, body: String?): JSONObject {
        var attempts = 0
        while (true) {
            attempts++
            val conn = (URL(url).openConnection() as HttpURLConnection)
            try {
                conn.requestMethod = method
                conn.connectTimeout = 20_000
                conn.readTimeout = 30_000
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("Notion-Version", NOTION_VERSION)
                conn.setRequestProperty("Content-Type", "application/json")
                if (body != null) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
                if (code == 429 && attempts <= 2) {
                    val retry = conn.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(1, 10) ?: 2
                    Thread.sleep(retry * 1000L)
                    continue
                }
                if (code !in 200..299) {
                    val msg = runCatching { JSONObject(text).optString("message") }.getOrNull().orEmpty()
                    throw IllegalStateException(
                        when {
                            code == 401 -> "Notion authorization failed. Reconnect Notion."
                            code == 403 -> "Notion cannot access that page. Share the parent page with your integration."
                            code == 404 -> "Notion page not found. Check the parent page link and that it is shared with the integration."
                            msg.isNotBlank() -> msg
                            else -> "Notion request failed (HTTP $code)."
                        },
                    )
                }
                // Gentle pacing to stay below Notion's average 3 requests/second.
                Thread.sleep(340)
                return if (text.isBlank()) JSONObject() else JSONObject(text)
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Raw request with caller-supplied auth header (used for the OAuth token exchange). */
    private fun rawRequest(method: String, url: String, body: String, headers: Map<String, String>): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = method
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Notion-Version", NOTION_VERSION)
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            if (code !in 200..299) {
                throw IllegalStateException(json.optString("error_description").ifBlank { json.optString("error").ifBlank { "Notion authorization failed (HTTP $code)." } })
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    private fun sanitizeTitle(value: String): String {
        val cleaned = value.filter { it == ' ' || it.code >= 0x20 }.trim()
        return cleaned.ifBlank { "Chat" }.take(120)
    }

    private fun monthTitle(year: Int, month: Int): String {
        val cal = Calendar.getInstance()
        cal.set(Calendar.YEAR, year)
        cal.set(Calendar.MONTH, month - 1)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        return SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(cal.time)
    }

    /** Extracts a 32-hex Notion page id from a pasted URL or bare id. */
    fun normalizePageId(raw: String): String {
        val compact = raw.trim().replace("-", "")
        val match = Regex("[0-9a-fA-F]{32}").findAll(raw).map { it.value }.lastOrNull()
            ?: compact.takeIf { it.length == 32 && it.all { ch -> ch.isDigit() || ch.lowercaseChar() in 'a'..'f' } }
            ?: return ""
        val hex = match.lowercase()
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }
}
