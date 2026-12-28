package app.waweb.local

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal MCP (Model Context Protocol) HTTP client used for Obsidian MCP servers.
 * Flow: initialize -> notifications/initialized -> tools/list -> tools/call.
 * Works with plain JSON responses and Streamable-HTTP SSE ("data: {...}") replies.
 */
object ObsidianMcp {
    private const val PROTOCOL = "2024-11-05"

    private data class Reply(val code: Int, val json: JSONObject?, val sessionId: String)

    private class Client(private val endpoint: String, private val secret: String) {
        var sessionId: String? = null
        private var nextId = 1

        private fun post(method: String, params: JSONObject?, notification: Boolean = false): Reply {
            val body = JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", method)
            if (params != null) body.put("params", params)
            if (!notification) body.put("id", nextId++)
            val conn = URL(endpoint).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 8_000
                conn.readTimeout = 20_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json, text/event-stream")
                if (secret.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $secret")
                sessionId?.let { conn.setRequestProperty("Mcp-Session-Id", it) }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val headerSession = conn.getHeaderField("Mcp-Session-Id") ?: conn.getHeaderField("mcp-session-id")
                if (!headerSession.isNullOrBlank()) sessionId = headerSession
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                return Reply(code, parseBody(text), sessionId.orEmpty())
            } finally {
                conn.disconnect()
            }
        }

        private fun parseBody(text: String): JSONObject? {
            val trimmed = text.trim()
            if (trimmed.startsWith("{")) return runCatching { JSONObject(trimmed) }.getOrNull()
            // SSE: one or more "data: {...}" lines. Use the last complete JSON object.
            var last: JSONObject? = null
            for (line in trimmed.lines()) {
                val payload = line.trim().removePrefix("data:").trim()
                if (payload.startsWith("{")) runCatching { JSONObject(payload) }.getOrNull()?.let { last = it }
            }
            return last
        }

        fun initialize() {
            val params = JSONObject()
                .put("protocolVersion", PROTOCOL)
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "ClawLink").put("version", BuildConfig.VERSION_NAME))
            val reply = post("initialize", params)
            if (reply.code !in 200..299 || reply.json?.has("error") == true) {
                val msg = reply.json?.optJSONObject("error")?.optString("message").orEmpty()
                throw IllegalStateException(when (reply.code) {
                    401, 403 -> "MCP server rejected authentication. Enter the server password/token or authenticate in the browser, then test again."
                    else -> msg.ifBlank { "MCP server returned HTTP ${reply.code}." }
                })
            }
            post("notifications/initialized", JSONObject(), notification = true)
        }

        fun tools(): List<JSONObject> {
            val reply = post("tools/list", JSONObject())
            val arr = reply.json?.optJSONObject("result")?.optJSONArray("tools") ?: return emptyList()
            val out = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
            return out
        }

        fun callTool(tool: JSONObject, args: JSONObject): JSONObject {
            val params = JSONObject().put("name", tool.optString("name")).put("arguments", args)
            val reply = post("tools/call", params)
            val error = reply.json?.optJSONObject("error")
            if (error != null) throw IllegalStateException(error.optString("message").ifBlank { "MCP tool call failed." })
            val result = reply.json?.optJSONObject("result") ?: throw IllegalStateException("MCP server returned no result.")
            if (result.optBoolean("isError", false)) {
                val text = extractText(result)
                throw IllegalStateException(text.ifBlank { "MCP tool call failed." })
            }
            return result
        }
    }

    private fun extractText(result: JSONObject): String {
        result.optJSONObject("structuredContent")?.let { sc ->
            for (key in listOf("content", "text", "value", "result", "data")) {
                val v = sc.optString(key, "")
                if (v.isNotBlank()) return v
            }
        }
        val content = result.optJSONArray("content") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val item = content.optJSONObject(i) ?: continue
            val text = item.optString("text", "")
            if (text.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(text)
            }
        }
        return sb.toString()
    }

    private fun argNamesForPath(tool: JSONObject): List<String> {
        val props = tool.optJSONObject("inputSchema")?.optJSONObject("properties") ?: return emptyList()
        val keys = props.keys()
        val names = ArrayList<String>()
        while (keys.hasNext()) names.add(keys.next())
        return names
    }

    private fun buildArgs(tool: JSONObject, path: String, content: String?, vaultPath: String): JSONObject {
        val props = tool.optJSONObject("inputSchema")?.optJSONObject("properties")
        val args = JSONObject()
        val names = argNamesForPath(tool)
        for (name in names) {
            val lower = name.lowercase()
            when {
                lower in setOf("path", "file", "filepath", "file_path", "filename", "name", "note", "notepath", "note_path", "file_name") -> args.put(name, path)
                lower in setOf("content", "text", "body", "data", "markdown") && content != null -> args.put(name, content)
                lower in setOf("vault", "vaultname", "vault_name") -> args.put(name, vaultPath)
                lower.contains("path") && !lower.contains("vault") -> args.put(name, path)
                lower.contains("content") && content != null -> args.put(name, content)
            }
        }
        if (props != null && !args.has("content") && content != null) {
            // Fall back to the first string-typed property that is not the path.
            val keys = props.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (args.has(key)) continue
                val type = props.optJSONObject(key)?.optString("type", "")
                if (type == "string" || type.isNullOrBlank()) { args.put(key, content); break }
            }
        }
        return args
    }

    private fun readArgs(tool: JSONObject, path: String, vaultPath: String): JSONObject {
        val props = tool.optJSONObject("inputSchema")?.optJSONObject("properties")
        val args = JSONObject()
        for (name in argNamesForPath(tool)) {
            val lower = name.lowercase()
            when {
                lower in setOf("vault", "vaultname", "vault_name") -> args.put(name, vaultPath)
                lower.contains("path") || lower in setOf("file", "filename", "name", "note") -> args.put(name, path)
            }
        }
        if (props != null && args.length() == 0) args.put("path", path)
        return args
    }

    private fun pickTools(tools: List<JSONObject>): Pair<JSONObject?, JSONObject?> {
        var read: JSONObject? = null
        var write: JSONObject? = null
        for (tool in tools) {
            val n = tool.optString("name").lowercase()
            val isRead = (n.contains("get") || n.contains("read") || n.contains("fetch")) &&
                (n.contains("file") || n.contains("note") || n.contains("content"))
            val isWrite = (n.contains("put") || n.contains("write") || n.contains("create") || n.contains("append") || n.contains("save")) &&
                (n.contains("file") || n.contains("note") || n.contains("content") || n.contains("text"))
            if (isRead && read == null) read = tool
            if (isWrite && write == null) write = tool
        }
        return read to write
    }

    /** Tests MCP connectivity and returns the JSON string expected by the settings UI. */
    fun test(endpoint: String, secret: String, vaultPath: String): String = try {
        val clean = endpoint.trim()
        require(clean.startsWith("https://") || clean.startsWith("http://")) { "Enter a valid HTTP(S) MCP server address." }
        val client = Client(clean, secret.trim())
        client.initialize()
        val tools = client.tools()
        if (tools.isEmpty()) {
            JSONObject().put("ok", false).put("message", "MCP server connected, but it exposes no tools.").toString()
        } else {
            val names = tools.take(6).joinToString(", ") { it.optString("name") }
            JSONObject().put("ok", true).put("message", "MCP connection successful · ${tools.size} tools available ($names)").toString()
        }
    } catch (e: Exception) {
        JSONObject().put("ok", false).put("message", e.message ?: "Could not reach the MCP server.").toString()
    }

    /** Appends one archive line to a note, de-duplicating by the embedded clawlink id. */
    fun appendLine(endpoint: String, secret: String, vaultPath: String, relativePath: String, line: String, marker: String): Boolean {
        return try {
            val clean = endpoint.trim()
            if (!clean.startsWith("https://") && !clean.startsWith("http://")) return false
            val client = Client(clean, secret.trim())
            client.initialize()
            val tools = client.tools()
            val (readTool, writeTool) = pickTools(tools)
            val target = writeTool ?: return false
            val fullPath = listOf(vaultPath.trim('/'), relativePath.trimStart('/')).filter { it.isNotBlank() }.joinToString("/")
            val existing = if (readTool != null) {
                runCatching { extractText(client.callTool(readTool, readArgs(readTool, fullPath, vaultPath))) }.getOrDefault("")
            } else ""
            if (existing.contains(marker)) return true
            val content = existing + line
            val args = buildArgs(target, fullPath, content, vaultPath)
            client.callTool(target, args)
            true
        } catch (_: Exception) { false }
    }
}
