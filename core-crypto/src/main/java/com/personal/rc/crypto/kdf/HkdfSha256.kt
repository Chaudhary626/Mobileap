package com.personal.rc.crypto.kdf

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.ceil

/**
 * Standard RFC 5869 HMAC-based Extract-and-Expand Key Derivation Function (HKDF) using SHA-256.
 */
object HkdfSha256 {
    private const val HMAC_ALGORITHM = "HmacSHA256"
    private const val HASH_LEN = 32

    /**
     * HKDF-Extract: Extracts a pseudorandom key (PRK) of fixed length from input keying material.
     */
    fun extract(salt: ByteArray?, ikm: ByteArray): ByteArray {
        val effectiveSalt = if (salt == null || salt.isEmpty()) {
            ByteArray(HASH_LEN)
        } else {
            salt
        }
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(effectiveSalt, HMAC_ALGORITHM))
        return mac.doFinal(ikm)
    }

    /**
     * HKDF-Expand: Expands a pseudorandom key (PRK) to an output keying material (OKM) of length [length].
     */
    fun expand(prk: ByteArray, info: ByteArray?, length: Int): ByteArray {
        require(length <= 255 * HASH_LEN) { "Requested output length ($length) is too long for HKDF-SHA256" }

        val n = ceil(length.toDouble() / HASH_LEN).toInt()
        val okm = ByteArray(length)
        var t = ByteArray(0)
        var generatedBytes = 0

        val mac = Mac.getInstance(HMAC_ALGORITHM)
        val keySpec = SecretKeySpec(prk, HMAC_ALGORITHM)

        for (i in 1..n) {
            mac.init(keySpec)
            mac.update(t)
            if (info != null && info.isNotEmpty()) {
                mac.update(info)
            }
            mac.update(i.toByte())
            t = mac.doFinal()

            val toCopy = minOf(HASH_LEN, length - generatedBytes)
            System.arraycopy(t, 0, okm, generatedBytes, toCopy)
            generatedBytes += toCopy
        }

        return okm
    }

    /**
     * Combined HKDF Extract & Expand.
     */
    fun deriveKey(salt: ByteArray?, ikm: ByteArray, info: ByteArray?, length: Int): ByteArray {
        val prk = extract(salt, ikm)
        return expand(prk, info, length)
    }
}
