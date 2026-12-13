package dev.minis.zipstreamx

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.IOException
import java.io.OutputStream

/**
 * OutputStream that creates a file under Download/ZipStream/<archive>/... via MediaStore
 * (no storage permission needed), keeping it pending until fully written.
 */
class MediaStoreSink(
    private val context: Context,
    archiveName: String,
    entryName: String,
) : OutputStream() {

    companion object {
        private val ILLEGAL = Regex("[/\\\\:*?\"<>|\\u0000-\\u001f]")

        fun sanitizePath(entryName: String): String {
            val parts = entryName.replace('\\', '/').split('/')
                .filter { it.isNotEmpty() && it != "." && it != ".." && !it.contains(':') }
            return parts.joinToString("/")
        }

        private fun names(archiveName: String, entryName: String): Triple<String, String, String> {
            val clean = sanitizePath(entryName)
            val fileName = ILLEGAL.replace(clean.substringAfterLast('/'), "_")
            val subDir = clean.substringBeforeLast('/', "")
            val relative = buildString {
                append(Environment.DIRECTORY_DOWNLOADS).append("/ZipStream/")
                append(ILLEGAL.replace(archiveName, "_"))
                if (subDir.isNotEmpty()) append('/').append(subDir)
                append('/')
            }
            return Triple(relative, fileName, clean)
        }

        /** True when a file with the same name, folder and size already exists. */
        fun exists(context: Context, archiveName: String, entryName: String, size: Long): Boolean {
            val (relative, fileName, _) = names(archiveName, entryName)
            val projection = arrayOf(MediaStore.MediaColumns.SIZE)
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                arrayOf(fileName, relative),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getLong(0) == size) return true
                }
            }
            return false
        }

        /** Deletes every downloaded file of [archiveName] (its Download/ZipStream/<name>/ tree). */
        fun deleteArchiveFiles(context: Context, archiveName: String): Int {
            val folder = ILLEGAL.replace(archiveName, "_")
            if (folder.isBlank()) return 0
            val prefix = "${Environment.DIRECTORY_DOWNLOADS}/ZipStream/$folder/"
            // LIKE wildcards in the folder name must not widen the match.
            val pattern = prefix
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            val ids = mutableListOf<Long>()
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'",
                arrayOf(pattern),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) ids += cursor.getLong(0)
            }
            var deleted = 0
            ids.forEach { id ->
                val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                if (context.contentResolver.delete(uri, null, null) > 0) deleted++
            }
            return deleted
        }
    }

    private val resolver = context.contentResolver
    private val values = ContentValues()
    private val uri: Uri
    private val stream: OutputStream
    private var finished = false

    init {
        val (relative, fileName, clean) = names(archiveName, entryName)
        if (clean.isEmpty()) throw IOException("Empty entry name")
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(fileName.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime)
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
        values.put(MediaStore.MediaColumns.IS_PENDING, 1)
        uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore rejected $relative$fileName")
        stream = resolver.openOutputStream(uri)
            ?: throw IOException("Cannot open output stream for $uri")
    }

    override fun write(b: Int) = stream.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) = stream.write(b, off, len)

    override fun flush() = stream.flush()

    override fun close() {
        if (finished) return
        finished = true
        stream.close()
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        resolver.update(uri, done, null, null)
    }

    /** Closes and deletes the partial file. */
    fun abort() {
        if (finished) return
        finished = true
        runCatching { stream.close() }
        runCatching { resolver.delete(uri, null, null) }
    }
}
