package aniyomi.lib.m3u8server

import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Some hosts ship HLS as a real PNG file instead of a playlist: the payload is stored
 * inside an extra PNG chunk whose type is `roUd` (0x726F7564). The chunk body starts with
 * a flags byte — bit 0 means the rest is a zlib (deflate) stream — followed by the actual
 * playlist text or MPEG-TS segment.
 *
 * A plain HLS player only sees `image/png` and gives up, which is exactly what makes such
 * a site unplayable in the app without this decoding step.
 */
object PngWrapper {
    private const val TAG = "PngWrapper"

    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    // "roUd" on rou.video, "roud" on the hosts this wrapper was first written for.
    private const val CHUNK_ROUD = 0x726F5564
    private const val CHUNK_ROUD_LC = 0x726F7564
    private const val FLAG_DEFLATE = 1

    fun isPng(data: ByteArray): Boolean {
        if (data.size < PNG_MAGIC.size) return false
        for (i in PNG_MAGIC.indices) {
            if (data[i] != PNG_MAGIC[i]) return false
        }
        return true
    }

    /** Returns the payload of the `roUd` chunk, or null when [data] is not such a wrapper. */
    fun unwrap(data: ByteArray): ByteArray? {
        if (!isPng(data)) return null

        var pos = PNG_MAGIC.size
        while (pos + 8 <= data.size) {
            val length = readInt(data, pos)
            if (length < 0 || pos + 12L + length > data.size) return null
            val type = readInt(data, pos + 4)
            val body = pos + 8

            if (type == CHUNK_ROUD || type == CHUNK_ROUD_LC) {
                if (length < 2) return null
                val payload = data.copyOfRange(body + 1, body + length)
                return if (data[body].toInt() and FLAG_DEFLATE != 0) {
                    inflate(payload)
                } else {
                    payload
                }
            }

            pos = body + length + 4 // chunk CRC
        }

        Log.w(TAG, "PNG wrapper without a roUd chunk (${data.size} bytes)")
        return null
    }

    /** Decodes [data] when it is a PNG wrapper, otherwise returns it untouched. */
    fun unwrapOrSelf(data: ByteArray): ByteArray = unwrap(data) ?: data

    private fun inflate(payload: ByteArray): ByteArray? = try {
        val inflater = Inflater()
        inflater.setInput(payload)
        val out = ByteArrayOutputStream(payload.size * 4)
        val buffer = ByteArray(16 * 1024)
        while (!inflater.finished()) {
            val read = inflater.inflate(buffer)
            if (read == 0) {
                if (inflater.needsInput() || inflater.needsDictionary()) break
            } else {
                out.write(buffer, 0, read)
            }
        }
        inflater.end()
        out.toByteArray()
    } catch (e: Exception) {
        Log.e(TAG, "Failed to inflate PNG payload: ${e.message}")
        null
    }

    private fun readInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
}
