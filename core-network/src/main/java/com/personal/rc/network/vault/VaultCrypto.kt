package com.personal.rc.network.vault

import com.personal.rc.crypto.CryptoConstants
import com.personal.rc.crypto.aead.ChaCha20Poly1305Engine
import com.personal.rc.crypto.kdf.HkdfSha256
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Memory-only encrypted stream format (".rcvault") for fail-safe VPS Vault uploads.
 *
 * File layout:
 *  - [0..3]   4 bytes: Magic "RCV1"
 *  - [4..5]   2 bytes: Video width (unsigned 16-bit big-endian)
 *  - [6..7]   2 bytes: Video height (unsigned 16-bit big-endian)
 *  - [8..23]  16 bytes: Random per-file HKDF salt
 *  - Repeated chunks until EOF:
 *      - [0]      1 byte: chunkType (CHUNK_CONFIG = 0x01, CHUNK_FRAME = 0x02)
 *      - [1..4]   4 bytes: encrypted payload length (big-endian int)
 *      - [5..N]   encryptedLen bytes: ChaCha20-Poly1305(fileKey, nonce, AAD, plaintext)
 */
object VaultCrypto {

    val MAGIC: ByteArray = byteArrayOf('R'.code.toByte(), 'C'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    const val HEADER_SIZE_BYTES = 24
    const val SALT_SIZE_BYTES = 16

    const val CHUNK_CONFIG: Byte = 0x01
    const val CHUNK_FRAME: Byte = 0x02

    private const val MAX_CHUNK_CIPHERTEXT_BYTES = 4 * 1024 * 1024 + CryptoConstants.MAC_SIZE_BYTES
    private val MASTER_INFO = "PrivateRemoteControl-Vault-v1".toByteArray(Charsets.UTF_8)
    private val FILE_INFO = "RCVault-FileKey-v1".toByteArray(Charsets.UTF_8)

    /**
     * Derives the deterministic 32-byte Master Vault Key shared by paired Agent and Controller.
     * Sorting the two Ed25519 public keys lexicographically guarantees identical HKDF input on both devices.
     */
    fun deriveMasterVaultKey(
        localPublicKey: ByteArray,
        peerPublicKey: ByteArray,
        relayToken: String
    ): ByteArray {
        val cmp = compareUnsigned(localPublicKey, peerPublicKey)
        val first = if (cmp <= 0) localPublicKey else peerPublicKey
        val second = if (cmp <= 0) peerPublicKey else localPublicKey

        val ikm = ByteArray(first.size + second.size)
        System.arraycopy(first, 0, ikm, 0, first.size)
        System.arraycopy(second, 0, ikm, first.size, second.size)

        val salt = relayToken.trim().lowercase().toByteArray(Charsets.UTF_8)
        return HkdfSha256.deriveKey(salt = salt, ikm = ikm, info = MASTER_INFO, length = CryptoConstants.KEY_SIZE_BYTES)
    }

    fun deriveFileKey(masterKey: ByteArray, fileSalt: ByteArray): ByteArray {
        require(masterKey.size == CryptoConstants.KEY_SIZE_BYTES) { "Invalid masterKey length" }
        require(fileSalt.size == SALT_SIZE_BYTES) { "Invalid fileSalt length" }
        return HkdfSha256.deriveKey(salt = fileSalt, ikm = masterKey, info = FILE_INFO, length = CryptoConstants.KEY_SIZE_BYTES)
    }

    fun generateFileSalt(): ByteArray {
        val salt = ByteArray(SALT_SIZE_BYTES)
        SecureRandom().nextBytes(salt)
        return salt
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val minLen = minOf(a.size, b.size)
        for (i in 0 until minLen) {
            val ai = a[i].toInt() and 0xFF
            val bi = b[i].toInt() and 0xFF
            if (ai != bi) return ai.compareTo(bi)
        }
        return a.size.compareTo(b.size)
    }

    internal fun buildNonce(chunkIndex: Long): ByteArray {
        val buffer = ByteBuffer.allocate(CryptoConstants.NONCE_SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(0)
        buffer.putLong(chunkIndex)
        return buffer.array()
    }

    internal fun buildAad(chunkType: Byte, chunkIndex: Long): ByteArray {
        val buffer = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
        buffer.put(chunkType)
        buffer.putLong(chunkIndex)
        return buffer.array()
    }

    internal fun readFullyOrNull(input: InputStream, dst: ByteArray): Int {
        var offset = 0
        while (offset < dst.size) {
            val n = input.read(dst, offset, dst.size - offset)
            if (n < 0) {
                return offset
            }
            offset += n
        }
        return offset
    }
}

data class VaultFileHeader(
    val width: Int,
    val height: Int,
    val fileSalt: ByteArray
) {
    fun encode(): ByteArray {
        require(fileSalt.size == VaultCrypto.SALT_SIZE_BYTES) { "Invalid salt size" }
        val buf = ByteBuffer.allocate(VaultCrypto.HEADER_SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
        buf.put(VaultCrypto.MAGIC)
        buf.putShort((width and 0xFFFF).toShort())
        buf.putShort((height and 0xFFFF).toShort())
        buf.put(fileSalt)
        return buf.array()
    }

    companion object {
        fun readFrom(input: InputStream): VaultFileHeader? {
            val raw = ByteArray(VaultCrypto.HEADER_SIZE_BYTES)
            val read = VaultCrypto.readFullyOrNull(input, raw)
            if (read < VaultCrypto.HEADER_SIZE_BYTES) {
                return null
            }
            if (!raw.copyOfRange(0, 4).contentEquals(VaultCrypto.MAGIC)) {
                throw IllegalArgumentException("Invalid vault file magic header")
            }
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
            buf.position(4)
            val width = buf.short.toInt() and 0xFFFF
            val height = buf.short.toInt() and 0xFFFF
            val salt = ByteArray(VaultCrypto.SALT_SIZE_BYTES)
            buf.get(salt)
            return VaultFileHeader(width = width, height = height, fileSalt = salt)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VaultFileHeader) return false
        return width == other.width && height == other.height && fileSalt.contentEquals(other.fileSalt)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + fileSalt.contentHashCode()
        return result
    }
}

data class DecryptedVaultChunk(
    val chunkType: Byte,
    val chunkIndex: Long,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecryptedVaultChunk) return false
        return chunkType == other.chunkType && chunkIndex == other.chunkIndex && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = chunkType.toInt()
        result = 31 * result + chunkIndex.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

class VaultChunkEncryptor(private val fileKey: ByteArray) {
    private val aead = ChaCha20Poly1305Engine()
    private var nextIndex = 0L

    @Synchronized
    fun encryptChunk(chunkType: Byte, plaintext: ByteArray): ByteArray {
        val idx = nextIndex++
        val nonce = VaultCrypto.buildNonce(idx)
        val aad = VaultCrypto.buildAad(chunkType, idx)
        val encrypted = aead.encrypt(fileKey, nonce, aad, plaintext)

        val out = ByteBuffer.allocate(5 + encrypted.size).order(ByteOrder.BIG_ENDIAN)
        out.put(chunkType)
        out.putInt(encrypted.size)
        out.put(encrypted)
        return out.array()
    }
}

class VaultChunkDecryptor(private val fileKey: ByteArray) {
    private val aead = ChaCha20Poly1305Engine()
    private var nextIndex = 0L

    /**
     * Reads and authenticates the next encrypted chunk.
     * Returns null on clean EOF or truncated trailing chunk (e.g. abrupt power loss mid-upload).
     */
    fun readNextChunk(input: InputStream): DecryptedVaultChunk? {
        val header = ByteArray(5)
        val headerBytes = VaultCrypto.readFullyOrNull(input, header)
        if (headerBytes < 5) {
            return null
        }

        val chunkType = header[0]
        val encryptedLen = ByteBuffer.wrap(header, 1, 4).order(ByteOrder.BIG_ENDIAN).int
        if (encryptedLen < CryptoConstants.MAC_SIZE_BYTES || encryptedLen > MAX_ALLOWED_CIPHER_LEN) {
            return null
        }

        val cipherBytes = ByteArray(encryptedLen)
        val bodyBytes = VaultCrypto.readFullyOrNull(input, cipherBytes)
        if (bodyBytes < encryptedLen) {
            // Truncated trailing chunk from unexpected disconnect/battery drop
            return null
        }

        val idx = nextIndex++
        val nonce = VaultCrypto.buildNonce(idx)
        val aad = VaultCrypto.buildAad(chunkType, idx)
        val plaintext = aead.decrypt(fileKey, nonce, aad, cipherBytes)
        return DecryptedVaultChunk(chunkType = chunkType, chunkIndex = idx, payload = plaintext)
    }

    companion object {
        private const val MAX_ALLOWED_CIPHER_LEN = 4 * 1024 * 1024 + CryptoConstants.MAC_SIZE_BYTES
    }
}
