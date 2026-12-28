package app.waweb.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * File-backed avatar storage. Large base64 blobs never live in SQLite or on the
 * JS bridge — only short stable URLs (or tiny data URLs under the size cap).
 *
 * Stored files: filesDir/avatars/{sha1}.jpg  (max edge 128px, JPEG quality 82)
 * Bridge/UI form: https://appassets.androidplatform.net/avatars/{sha1}.jpg
 */
object AvatarStore {
    private const val TAG = "ClawLinkAvatar"
    const val MAX_EDGE = 128
    const val JPEG_QUALITY = 82
    const val INLINE_CAP = 12_000
    const val ABSOLUTE_CAP = 200_000

    private fun dir(context: Context): File =
        File(context.filesDir, "avatars").also { if (!it.exists()) it.mkdirs() }

    fun isDataUrl(value: String): Boolean =
        value.startsWith("data:image/jpeg;base64,") ||
            value.startsWith("data:image/png;base64,") ||
            value.startsWith("data:image/webp;base64,")

    fun isRemoteUrl(value: String): Boolean =
        value.startsWith("https://pps.whatsapp.net/") ||
            value.startsWith("https://mmg.whatsapp.net/")

    fun isClawAvatarUrl(value: String): Boolean =
        value.startsWith("https://appassets.androidplatform.net/avatars/")

    fun persist(context: Context, dataUrl: String): String {
        val raw = dataUrl.trim()
        if (raw.isBlank() || raw.length > ABSOLUTE_CAP) return ""
        if (isRemoteUrl(raw) || isClawAvatarUrl(raw)) return raw
        if (!isDataUrl(raw)) return ""
        if (raw.length <= INLINE_CAP) return raw

        return runCatching {
            val comma = raw.indexOf(',')
            if (comma < 0) return ""
            val bytes = Base64.decode(raw.substring(comma + 1), Base64.DEFAULT)
            if (bytes.isEmpty() || bytes.size > ABSOLUTE_CAP) return ""

            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return ""

            var sample = 1
            val maxSide = maxOf(opts.outWidth, opts.outHeight)
            while (maxSide / sample > MAX_EDGE * 2) sample *= 2

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val original = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return ""
            val scaled = scaleDown(original, MAX_EDGE)
            if (scaled !== original) original.recycle()

            val hash = sha1(bytes).take(24)
            val file = File(dir(context), "$hash.jpg")
            if (!file.exists() || file.length() == 0L) {
                FileOutputStream(file).use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                }
            }
            scaled.recycle()
            "https://appassets.androidplatform.net/avatars/$hash.jpg"
        }.getOrElse {
            Log.w(TAG, "persist failed: ${it.javaClass.simpleName}")
            ""
        }
    }

    fun resolveFile(context: Context, urlOrPath: String): File? {
        val name = when {
            isClawAvatarUrl(urlOrPath) -> urlOrPath.substringAfterLast('/').substringBefore('?')
            urlOrPath.matches(Regex("^[a-f0-9]{16,40}\\.jpe?g$", RegexOption.IGNORE_CASE)) -> urlOrPath
            else -> return null
        }
        if (name.contains("..") || name.contains('/')) return null
        val file = File(dir(context), name)
        return if (file.isFile && file.length() > 0) file else null
    }

    private fun scaleDown(src: Bitmap, maxEdge: Int): Bitmap {
        val w = src.width
        val h = src.height
        val edge = maxOf(w, h)
        if (edge <= maxEdge) return src
        val scale = maxEdge.toFloat() / edge
        val nw = (w * scale).toInt().coerceAtLeast(1)
        val nh = (h * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    private fun sha1(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
