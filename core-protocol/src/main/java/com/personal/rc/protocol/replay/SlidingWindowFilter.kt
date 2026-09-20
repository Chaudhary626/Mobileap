package com.personal.rc.protocol.replay

import com.personal.rc.crypto.CryptoConstants

/**
 * 128-bit sliding window anti-replay filter.
 */
class SlidingWindowFilter(
    private val windowSize: Int = CryptoConstants.SLIDING_WINDOW_SIZE
) {
    private var maxSeq: Long = -1L
    private var bitmapLow: Long = 0L   // Represents offsets 0..63
    private var bitmapHigh: Long = 0L  // Represents offsets 64..127

    /**
     * Verifies sequence number against the sliding window.
     *
     * @param seq sequence number from incoming frame
     * @return true if sequence number is fresh and accepted, false if replay/duplicate or too old
     */
    @Synchronized
    fun checkAndAdd(seq: Long): Boolean {
        if (seq < 0) return false

        // First packet in session
        if (maxSeq == -1L) {
            maxSeq = seq
            bitmapLow = 1L
            bitmapHigh = 0L
            return true
        }

        if (seq > maxSeq) {
            val diff = seq - maxSeq
            if (diff >= windowSize) {
                bitmapLow = 1L
                bitmapHigh = 0L
            } else {
                shiftBitmap(diff.toInt())
                bitmapLow = bitmapLow or 1L
            }
            maxSeq = seq
            return true
        } else {
            val diff = (maxSeq - seq).toInt()
            if (diff >= windowSize) {
                // Packet too old, outside sliding window
                return false
            }

            if (isBitSet(diff)) {
                // Packet already seen (replay detected)
                return false
            }

            setBit(diff)
            return true
        }
    }

    private fun shiftBitmap(shift: Int) {
        if (shift <= 0) return
        if (shift >= 128) {
            bitmapLow = 0L
            bitmapHigh = 0L
            return
        }

        if (shift >= 64) {
            bitmapHigh = bitmapLow shl (shift - 64)
            bitmapLow = 0L
        } else {
            bitmapHigh = (bitmapHigh shl shift) or (bitmapLow ushr (64 - shift))
            bitmapLow = bitmapLow shl shift
        }
    }

    private fun isBitSet(offset: Int): Boolean {
        return if (offset < 64) {
            (bitmapLow and (1L shl offset)) != 0L
        } else {
            (bitmapHigh and (1L shl (offset - 64))) != 0L
        }
    }

    private fun setBit(offset: Int) {
        if (offset < 64) {
            bitmapLow = bitmapLow or (1L shl offset)
        } else {
            bitmapHigh = bitmapHigh or (1L shl (offset - 64))
        }
    }

    @Synchronized
    fun reset() {
        maxSeq = -1L
        bitmapLow = 0L
        bitmapHigh = 0L
    }
}
