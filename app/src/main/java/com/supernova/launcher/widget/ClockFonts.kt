package com.supernova.launcher.widget

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.LruCache
import com.supernova.launcher.data.LabelOrder
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

// Only keys created by the importer are allowed to address files, even after a layout import.
internal object ClockFonts {
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val NAME_LENGTH = 48
    private const val CACHE_SIZE = 8
    private const val TRUE_TYPE = 0x00010000
    private const val OPEN_TYPE = 0x4F54544F
    private const val MAC_TRUE_TYPE = 0x74727565
    private val keyPattern = Regex("[a-f0-9]{64}_[\\p{L}\\p{N} ._()-]{1,$NAME_LENGTH}")
    private val cache by lazy { LruCache<String, Typeface>(CACHE_SIZE) }

    fun label(key: String) = key.substringAfter('_')
    fun validKey(key: String) = keyPattern.matches(key)
    private fun directory(context: Context) = File(context.noBackupFilesDir, "clock-fonts")

    fun available(context: Context): List<String> =
        directory(context).list().orEmpty().filter(::validKey).sortedWith(LabelOrder.by { label(it) })

    fun cached(key: String) = cache.get(key)

    fun load(context: Context, key: String): Typeface? {
        if (!validKey(key)) return null
        return cached(key) ?: runCatching {
            Typeface.Builder(File(directory(context), key)).build()?.also { cache.put(key, it) }
        }.getOrNull()
    }

    // Stream to private storage without trusting a provider's size or file extension.
    fun copyAndHash(input: InputStream, target: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        target.outputStream().buffered().use { out ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_BYTES)
                digest.update(buffer, 0, count)
                out.write(buffer, 0, count)
            }
        }
        val signature = DataInputStream(target.inputStream()).use { it.readInt() }
        require(signature == TRUE_TYPE || signature == OPEN_TYPE || signature == MAC_TRUE_TYPE)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun importFont(context: Context, uri: Uri): String {
        require(uri.scheme == "content")
        val resolver = context.contentResolver
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull().orEmpty().substringBeforeLast('.')
            .replace(Regex("[^\\p{L}\\p{N} ._()-]"), "_").trim().take(NAME_LENGTH).ifBlank { "Font" }
        val dir = directory(context)
        dir.mkdirs()
        val temp = File.createTempFile("font-", ".tmp", dir)
        try {
            val hash = requireNotNull(resolver.openInputStream(uri)).use { copyAndHash(it, temp) }
            val key = available(context).firstOrNull { it.startsWith(hash) } ?: "${hash}_$name"
            val face = requireNotNull(Typeface.Builder(temp).build())
            check(temp.renameTo(File(dir, key)))
            cache.put(key, face)
            return key
        } finally {
            temp.delete()
        }
    }
}
