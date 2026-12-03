package com.v1per.synthx.data.sxmic

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Thrown from an upload body when the song itself is the problem ([reason] `changed` or `unreadable`). It is not an
 * [IOException], so it passes the HTTP client's network handling; the connection is closed before the body is
 * complete, so the PC deletes its partial copy (PROTOCOL.md 7.9).
 */
class SxmicSourceException(val reason: SxmicSkipReason) : Exception("The song cannot be sent: ${reason.wire}")

/**
 * One song's upload body, read from [input] exactly once: every block goes to the connection, the whole-file
 * SHA-256 and the song-ID computation in the same pass. The last block is held back until the end of the file is
 * reached, so a file whose ID or length no longer matches is aborted before its body is complete. [onSent] sees
 * the bytes written so far.
 */
internal class SxmicUploadReader(
    private val song: SxmicUploadSong,
    private val input: InputStream,
    private val blockBytes: Int = BLOCK_BYTES,
    private val onSent: (Long) -> Unit = {},
) : SxmicUploadBody {
    /** The whole file's SHA-256 (lowercase hex), set once the body was written in full. */
    @Volatile var sha256Hex: String? = null
        private set

    override fun writeTo(out: OutputStream, control: SxmicCallControl) {
        val digest = MessageDigest.getInstance("SHA-256")
        val id = SxmicSongIdBuilder(song.size)
        val buffers = arrayOf(ByteArray(blockBytes), ByteArray(blockBytes))
        var current = 0
        var held: ByteArray? = null
        var heldLength = 0
        var sent = 0L
        fun flushHeld() {
            val block = held ?: return
            out.write(block, 0, heldLength)
            sent += heldLength
            control.progress(sent)
            onSent(sent)
        }
        while (true) {
            val block = buffers[current]
            val read = readBlock(block)
            if (read < 0) break
            if (id.count + read > song.size) throw SxmicSourceException(SxmicSkipReason.CHANGED)
            digest.update(block, 0, read)
            id.update(block, 0, read)
            flushHeld()
            held = block
            heldLength = read
            current = 1 - current
        }
        // finish() is null for a short file too, so a wrong byte count is caught here as well.
        if (id.finish() != song.id) throw SxmicSourceException(SxmicSkipReason.CHANGED)
        flushHeld()
        sha256Hex = SxmicSongId.toHex(digest.digest())
    }

    /** One read of up to a block; -1 at the end. A read error is the song's problem, not the network's. */
    private fun readBlock(block: ByteArray): Int = try {
        var total = 0
        while (total < block.size) {
            val read = input.read(block, total, block.size - total)
            if (read < 0) break
            total += read
        }
        if (total == 0) -1 else total
    } catch (_: IOException) {
        throw SxmicSourceException(SxmicSkipReason.UNREADABLE)
    } catch (_: SecurityException) {
        throw SxmicSourceException(SxmicSkipReason.UNREADABLE)
    }

    companion object {
        const val BLOCK_BYTES = 64 * 1024
    }
}
