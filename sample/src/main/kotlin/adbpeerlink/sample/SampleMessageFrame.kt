package adbpeerlink.sample

import adbpeerlink.PeerSession
import java.io.IOException
import java.nio.ByteBuffer

internal const val MAX_MESSAGE_BYTES = 16 * 1024

internal fun encodeSampleMessage(bytes: ByteArray): ByteArray =
    ByteBuffer.allocate(Int.SIZE_BYTES + bytes.size)
        .putInt(bytes.size)
        .put(bytes)
        .array()

internal suspend fun PeerSession.readSampleMessage(): String {
    val length = ByteBuffer.wrap(readExactly(Int.SIZE_BYTES)).int
    if (length !in 1..MAX_MESSAGE_BYTES) {
        throw IOException("Invalid message length")
    }
    return readExactly(length).decodeToString()
}
