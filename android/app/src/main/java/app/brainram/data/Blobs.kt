package app.brainram.data

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** A file copied into the blob store, named by its SHA-256. */
data class StoredBlob(
    val hash: String,
    val size: Long,
    val mime: String,
    val fileName: String?,
    val width: Int?,
    val height: Int?,
)

/** Content-addressed local copies of attachments: `files/blobs/<sha256>`. */
class BlobStore(root: File, private val resolver: ContentResolver) {
    private val base = File(root, "blobs")
    private val dir: File get() = base.apply { mkdirs() }

    fun file(hash: String): File? = File(dir, hash).takeIf { it.isFile }

    fun import(uri: Uri): StoredBlob {
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment
        val input = resolver.openInputStream(uri) ?: error("cannot read $uri")
        return store(input, mime, name)
    }

    /** Saves a blob fetched from the server; the hash is checked before it is kept. */
    fun save(expectedHash: String, input: InputStream): File {
        val tmp = File.createTempFile("download", null, dir)
        val hash = input.use { copyHashing(it, tmp) }.first
        if (hash != expectedHash) {
            tmp.delete()
            error("blob hash mismatch")
        }
        val dest = File(dir, hash)
        if (!tmp.renameTo(dest)) tmp.delete()
        return dest
    }

    private fun store(input: InputStream, mime: String, name: String?): StoredBlob {
        val tmp = File.createTempFile("import", null, dir)
        val (hash, size) = input.use { copyHashing(it, tmp) }
        val dest = File(dir, hash)
        if (dest.exists()) tmp.delete() else if (!tmp.renameTo(dest)) error("cannot store blob")
        var w: Int? = null
        var h: Int? = null
        if (mime.startsWith("image/")) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(dest.path, o)
            if (o.outWidth > 0) { w = o.outWidth; h = o.outHeight }
        }
        return StoredBlob(hash, size, mime, name, w, h)
    }

    private fun copyHashing(input: InputStream, out: File): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        var size = 0L
        out.outputStream().use { o ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                o.write(buf, 0, n)
                size += n
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) } to size
    }
}
