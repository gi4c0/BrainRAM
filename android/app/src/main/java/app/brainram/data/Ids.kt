package app.brainram.data

import java.security.SecureRandom

private val random = SecureRandom()

/** UUIDv7: time-ordered, so rows created offline sort and index well. */
fun uuid7(nowMs: Long = System.currentTimeMillis()): String {
    val b = ByteArray(16)
    random.nextBytes(b)
    for (i in 0 until 6) b[i] = (nowMs ushr (40 - 8 * i)).toByte()
    b[6] = ((b[6].toInt() and 0x0f) or 0x70).toByte()
    b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
    val hex = b.joinToString("") { "%02x".format(it) }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
}
