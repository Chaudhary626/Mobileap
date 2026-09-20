package com.personal.rc.crypto

object CryptoConstants {
    const val KEY_SIZE_BYTES = 32
    const val MAC_SIZE_BYTES = 16
    const val NONCE_SIZE_BYTES = 12
    const val ED25519_SIG_SIZE_BYTES = 64
    const val SAS_DIGIT_COUNT = 6
    const val REKEY_PACKET_THRESHOLD = 50_000L
    const val REKEY_TIME_THRESHOLD_MS = 30 * 60 * 1000L // 30 minutes
    const val SLIDING_WINDOW_SIZE = 128
}
