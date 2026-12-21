package dev.aah.lab

import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId

/** Observes an already-budgeted working tree stream; never reads ahead or stores file bodies.
 * A result proves that Git automatic check-in preserves the raw blob despite its CRLFs.
 * Missing/partial reads are not evidence. This does not implement a clean filter.
 */
internal class GitAutoPreviewWitness(private val size: Long, private val rawBinary: (ObjectId) -> Unit) {
    private val digest = Constants.newMessageDigest().apply {
        update("blob $size\u0000".toByteArray(Charsets.US_ASCII))
    }
    private var seen = 0L
    private var previous = -1
    private var crlf = false
    private var binary = false
    private var printable = 0L
    private var controls = 0L

    fun read(value: Int) {
        digest.update(value.toByte())
        inspect(value)
        finish(1)
    }

    fun read(bytes: ByteArray, offset: Int, count: Int) {
        digest.update(bytes, offset, count)
        if (!crlf || !binary) for (i in offset until offset + count) inspect(bytes[i].toInt() and 255)
        finish(count)
    }

    private fun inspect(value: Int) {
        if (previous == 13) {
            if (value == 10) crlf = true else binary = true
        }
        if (previous == 26 && value >= 0) controls++ // one final DOS EOF is not a control
        when (value) {
            -1, 10, 13, 26 -> Unit
            0 -> binary = true
            in 1..7, 11, in 14..25, in 28..31, 127 -> controls++
            else -> printable++ // including BS, TAB, FF and ESC
        }
        previous = value
    }

    private fun finish(count: Int) {
        seen += count
        if (seen == size) {
            inspect(-1) // a final lone CR is binary
            if (crlf && (binary || controls > printable / 128)) rawBinary(ObjectId.fromRaw(digest.digest()))
        }
    }
}
