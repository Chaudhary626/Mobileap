package com.personal.rc.network.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class VaultCryptoTest {

    @Test
    fun masterKeyIsSymmetricAcrossAgentAndController() {
        val keyA = ByteArray(32) { (it * 3 + 1).toByte() }
        val keyB = ByteArray(32) { (255 - it * 5).toByte() }
        val token = "0123456789abcdef0123456789abcdef"

        val agentMaster = VaultCrypto.deriveMasterVaultKey(keyA, keyB, token)
        val controllerMaster = VaultCrypto.deriveMasterVaultKey(keyB, keyA, token.uppercase())

        assertArrayEquals(agentMaster, controllerMaster)
    }

    @Test
    fun encryptAndDecryptChunksHandlesTruncatedTailGracefully() {
        val keyA = ByteArray(32) { (it + 1).toByte() }
        val keyB = ByteArray(32) { (it + 40).toByte() }
        val master = VaultCrypto.deriveMasterVaultKey(keyA, keyB, "abcdef0123456789abcdef0123456789")
        val salt = VaultCrypto.generateFileSalt()
        val fileKey = VaultCrypto.deriveFileKey(master, salt)

        val streamBytes = ByteArrayOutputStream()
        val header = VaultFileHeader(width = 432, height = 960, fileSalt = salt)
        streamBytes.write(header.encode())

        val encryptor = VaultChunkEncryptor(fileKey)
        val configPayload = "{\"width\":432,\"height\":960}".toByteArray(Charsets.UTF_8)
        val frame1Payload = ByteArray(128) { it.toByte() }
        val frame2Payload = ByteArray(256) { (255 - it).toByte() }

        streamBytes.write(encryptor.encryptChunk(VaultCrypto.CHUNK_CONFIG, configPayload))
        streamBytes.write(encryptor.encryptChunk(VaultCrypto.CHUNK_FRAME, frame1Payload))
        val frame2Chunk = encryptor.encryptChunk(VaultCrypto.CHUNK_FRAME, frame2Payload)
        // Simulate battery drop truncating the final chunk mid-transmission
        streamBytes.write(frame2Chunk, 0, frame2Chunk.size / 2)

        val input = ByteArrayInputStream(streamBytes.toByteArray())
        val decodedHeader = VaultFileHeader.readFrom(input)
        assertNotNull(decodedHeader)
        assertEquals(432, decodedHeader!!.width)
        assertEquals(960, decodedHeader.height)

        val decryptor = VaultChunkDecryptor(VaultCrypto.deriveFileKey(master, decodedHeader.fileSalt))
        val chunk0 = decryptor.readNextChunk(input)
        assertNotNull(chunk0)
        assertEquals(VaultCrypto.CHUNK_CONFIG, chunk0!!.chunkType)
        assertArrayEquals(configPayload, chunk0.payload)

        val chunk1 = decryptor.readNextChunk(input)
        assertNotNull(chunk1)
        assertEquals(VaultCrypto.CHUNK_FRAME, chunk1!!.chunkType)
        assertArrayEquals(frame1Payload, chunk1.payload)

        // Truncated final chunk returns null cleanly without crashing
        val chunk2 = decryptor.readNextChunk(input)
        assertNull(chunk2)
    }
}
