package dev.pipedeck.application.logs

import java.util.zip.CRC32

/**
 * Fly can only (re)connect to a build log from the start, so after a reconnect the already-received prefix
 * arrives again. This drops that prefix, checking with a checksum that the replay really matches what was shown;
 * a different replay reports [Result.Mismatch] so the caller reloads the log cleanly instead of splicing.
 */
class ReplayFilter {
    sealed interface Result {
        /** Text not seen before (possibly empty while the prefix is being skipped). */
        data class Pass(val text: String) : Result
        data object Mismatch : Result
    }

    private var receivedChars = 0L
    private val receivedCrc = CRC32()

    private var skipping = false
    private var targetChars = 0L
    private var targetCrc = 0L
    private var replayChars = 0L
    private val replayCrc = CRC32()

    /** True while a replayed prefix is still being matched. */
    val isSkipping: Boolean get() = skipping

    val received: Long get() = receivedChars

    fun reset() {
        receivedChars = 0; receivedCrc.reset(); skipping = false
    }

    /** Call when a new connection starts; everything received so far is expected again first. */
    fun beginReplay() {
        skipping = receivedChars > 0
        targetChars = receivedChars; targetCrc = receivedCrc.value
        replayChars = 0; replayCrc.reset()
    }

    fun accept(text: String): Result {
        if (!skipping) { record(receivedCrc, text); receivedChars += text.length; return Result.Pass(text) }
        val take = minOf(text.length.toLong(), targetChars - replayChars).toInt()
        record(replayCrc, text, take)
        replayChars += take
        if (replayChars < targetChars) return Result.Pass("")
        skipping = false
        if (replayCrc.value != targetCrc) return Result.Mismatch
        val rest = text.substring(take)
        record(receivedCrc, rest); receivedChars += rest.length
        return Result.Pass(rest)
    }

    private fun record(crc: CRC32, text: String, length: Int = text.length) {
        for (i in 0 until length) { val c = text[i].code; crc.update(c ushr 8); crc.update(c and 0xFF) }
    }
}
