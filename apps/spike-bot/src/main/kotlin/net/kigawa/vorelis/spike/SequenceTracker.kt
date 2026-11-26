package net.kigawa.vorelis.spike

import java.util.BitSet

internal class SequenceTracker {
    data class Observation(
        val missing: Int = 0,
        val duplicate: Boolean = false,
        val outOfOrder: Boolean = false,
    )

    private data class StreamKey(val userId: Long, val ssrc: Int)

    private class Stream(firstSequence: Int) {
        private var latest = firstSequence
        private val seen = BitSet(65536).apply { set(firstSequence) }

        fun observe(sequence: Int): Observation {
            val distance = (sequence - latest) and 0xffff
            if (distance in 1..0x7fff) {
                if (sequence < latest) {
                    seen.clear(latest + 1, 65536)
                    seen.clear(0, sequence)
                } else {
                    seen.clear(latest + 1, sequence)
                }
                seen.set(sequence)
                latest = sequence
                return Observation(missing = distance - 1)
            }
            if (seen[sequence]) return Observation(duplicate = true)

            seen.set(sequence)
            return Observation(outOfOrder = true)
        }
    }

    private val streams = mutableMapOf<StreamKey, Stream>()

    @Synchronized
    fun observe(userId: Long, ssrc: Int, sequence: Int): Observation {
        require(sequence in 0..0xffff)
        val key = StreamKey(userId, ssrc)
        val stream = streams[key]
        if (stream != null) return stream.observe(sequence)

        streams[key] = Stream(sequence)
        return Observation()
    }
}
