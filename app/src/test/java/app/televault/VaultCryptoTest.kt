package app.televault

import app.televault.vault.VaultCrypto
import app.televault.vault.VaultDecryptor
import app.televault.vault.VaultFileMeta
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random

class VaultCryptoTest {

    private val masterKey = VaultCrypto.newMasterKey()
    private val chunk = VaultCrypto.CHUNK_SIZE_BYTES

    // Cheap Argon2id parameters for tests; production defaults are checked
    // separately in wrapMasterKeyProductionParameters.
    private fun wrapCheap(secret: String): String =
        VaultCrypto.wrapMasterKey(masterKey, secret, timeCost = 1, memoryKiB = 1024, parallelism = 1)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun metaFor(plain: ByteArray, name: String = "ছবি 01 (final).jpg") = VaultFileMeta(
        name = name,
        mimeType = "image/jpeg",
        sizeBytes = plain.size.toLong(),
        sha256 = sha256Hex(plain),
        createdAtMs = 1_767_000_000_000L,
        album = "Camera",
        relativePath = "DCIM/Camera",
        durationSeconds = 42,
        originalPath = "/storage/emulated/0/DCIM/Camera/$name",
    )

    private fun encrypt(plain: ByteArray, meta: VaultFileMeta = metaFor(plain)): ByteArray {
        val out = ByteArrayOutputStream()
        VaultCrypto.encryptStream(ByteArrayInputStream(plain), out, masterKey, meta)
        return out.toByteArray()
    }

    private fun decrypt(blob: ByteArray, key: ByteArray = masterKey): Pair<ByteArray, VaultFileMeta> {
        val out = ByteArrayOutputStream()
        val meta = VaultCrypto.decryptStream(ByteArrayInputStream(blob), out, key)
        return out.toByteArray() to meta
    }

    private inline fun <reified T : Exception> assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            if (e is T) return
            throw AssertionError("expected ${T::class.simpleName} but got $e", e)
        }
        fail("expected ${T::class.simpleName}, nothing was thrown")
    }

    private fun ByteArray.containsSubsequence(needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    /** Offset of the first content chunk, from the header's metadata length. */
    private fun headerLength(blob: ByteArray): Int {
        // magic(4) ver(1) base(8) metaNonce(12) wrappedKey(60) metaLen(4) metaCt
        val metaLenOffset = 4 + 1 + 8 + 12 + 60
        val metaLen = ((blob[metaLenOffset].toInt() and 0xFF) shl 24) or
            ((blob[metaLenOffset + 1].toInt() and 0xFF) shl 16) or
            ((blob[metaLenOffset + 2].toInt() and 0xFF) shl 8) or
            (blob[metaLenOffset + 3].toInt() and 0xFF)
        return metaLenOffset + 4 + metaLen
    }

    // ---- Master key wrapping -------------------------------------------

    @Test
    fun newMasterKeyIs32RandomBytes() {
        val a = VaultCrypto.newMasterKey()
        val b = VaultCrypto.newMasterKey()
        assertEquals(32, a.size)
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun wrapUnwrapRoundTripWithPinAndRecoveryKey() {
        val pinWrapped = wrapCheap("135790")
        assertArrayEquals(masterKey, VaultCrypto.unwrapMasterKey(pinWrapped, "135790"))

        val recovery = VaultCrypto.normalizeRecoveryKey(VaultCrypto.generateRecoveryKey())
        val recoveryWrapped = wrapCheap(recovery)
        assertArrayEquals(masterKey, VaultCrypto.unwrapMasterKey(recoveryWrapped, recovery))
        // Different secrets produce unrelated wrapped blobs.
        assertFalse(pinWrapped == recoveryWrapped)
    }

    @Test
    fun unwrapWithWrongPinThrows() {
        val wrapped = wrapCheap("135790")
        assertThrows<Exception> { VaultCrypto.unwrapMasterKey(wrapped, "135791") }
        assertThrows<Exception> { VaultCrypto.unwrapMasterKey(wrapped, "") }
    }

    @Test
    fun unwrapTamperedWrappedKeyThrows() {
        val wrapped = wrapCheap("135790")
        val blob = Base64.getDecoder().decode(wrapped)
        // Flip a ciphertext byte.
        val tamperedCt = blob.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows<Exception> {
            VaultCrypto.unwrapMasterKey(Base64.getEncoder().encodeToString(tamperedCt), "135790")
        }
        // Flip a salt byte (header is AAD-bound, and the KDF output changes).
        val tamperedSalt = blob.copyOf().also { it[16] = (it[16].toInt() xor 1).toByte() }
        assertThrows<Exception> {
            VaultCrypto.unwrapMasterKey(Base64.getEncoder().encodeToString(tamperedSalt), "135790")
        }
        // Tamper with the encoded KDF parameters.
        val tamperedParams = blob.copyOf().also { it[9] = (it[9].toInt() xor 1).toByte() }
        assertThrows<Exception> {
            VaultCrypto.unwrapMasterKey(Base64.getEncoder().encodeToString(tamperedParams), "135790")
        }
        assertThrows<Exception> { VaultCrypto.unwrapMasterKey("not base64!!", "135790") }
        assertThrows<Exception> { VaultCrypto.unwrapMasterKey("", "135790") }
    }

    @Test
    fun wrapMasterKeyProductionParameters() {
        // One full-strength wrap+unwrap: verifies the production default
        // really is Argon2id t=3, m=32 MiB, p=1 as encoded in the header.
        val wrapped = VaultCrypto.wrapMasterKey(masterKey, "246810")
        val blob = Base64.getDecoder().decode(wrapped)
        fun u32(offset: Int) = ((blob[offset].toInt() and 0xFF) shl 24) or
            ((blob[offset + 1].toInt() and 0xFF) shl 16) or
            ((blob[offset + 2].toInt() and 0xFF) shl 8) or
            (blob[offset + 3].toInt() and 0xFF)
        assertEquals(3, u32(6)) // time cost
        assertEquals(32 * 1024, u32(10)) // memory KiB
        assertEquals(1, blob[14].toInt()) // parallelism
        assertArrayEquals(masterKey, VaultCrypto.unwrapMasterKey(wrapped, "246810"))
        assertThrows<Exception> { VaultCrypto.unwrapMasterKey(wrapped, "246811") }
    }

    // ---- Recovery key ----------------------------------------------------

    @Test
    fun recoveryKeyFormatAndNormalize() {
        val key = VaultCrypto.generateRecoveryKey()
        assertTrue(key, key.matches(Regex("([0-9A-Z]{5}-){10}[0-9A-Z]{5}")))
        assertEquals(key, VaultCrypto.normalizeRecoveryKey(key))
        // Case, spaces and missing dashes are tolerated.
        assertEquals(key, VaultCrypto.normalizeRecoveryKey(key.lowercase()))
        assertEquals(key, VaultCrypto.normalizeRecoveryKey(key.replace("-", " ")))
        assertEquals(key, VaultCrypto.normalizeRecoveryKey(key.replace("-", "")))
        assertEquals(key, VaultCrypto.normalizeRecoveryKey("  $key\n"))
        // Look-alike letters read back as the intended symbols.
        val lookAlikes = key.replace('0', 'O').replace('1', 'l').replace('V', 'U')
        assertEquals(key, VaultCrypto.normalizeRecoveryKey(lookAlikes))
        // Two generated keys differ.
        assertFalse(key == VaultCrypto.generateRecoveryKey())
    }

    @Test
    fun recoveryKeyChecksumAndFormatErrorsThrow() {
        val key = VaultCrypto.generateRecoveryKey()
        val symbols = key.replace("-", "").toCharArray()
        // Corrupt a checksum symbol (index 53 is pure checksum bits): the
        // payload is unchanged, so the checksum must mismatch.
        symbols[53] = if (symbols[53] == '0') '1' else '0'
        assertThrows<IllegalArgumentException> {
            VaultCrypto.normalizeRecoveryKey(String(symbols))
        }
        // Splice another key's checksum symbols onto this payload: symbols
        // 52..54 are pure checksum bits, so a differing tail guarantees a
        // checksum mismatch for this payload.
        val own = key.replace("-", "")
        var other = VaultCrypto.generateRecoveryKey().replace("-", "")
        while (other.substring(52) == own.substring(52)) {
            other = VaultCrypto.generateRecoveryKey().replace("-", "")
        }
        assertThrows<IllegalArgumentException> {
            VaultCrypto.normalizeRecoveryKey(own.substring(0, 52) + other.substring(52))
        }
        assertThrows<IllegalArgumentException> { VaultCrypto.normalizeRecoveryKey("") }
        assertThrows<IllegalArgumentException> { VaultCrypto.normalizeRecoveryKey(key.dropLast(1)) }
        assertThrows<IllegalArgumentException> { VaultCrypto.normalizeRecoveryKey(key + "0") }
        assertThrows<IllegalArgumentException> {
            VaultCrypto.normalizeRecoveryKey(key.replaceRange(0, 1, "!"))
        }
    }

    // ---- encryptBytes / decryptBytes -------------------------------------

    @Test
    fun encryptBytesRoundTripAndAadBinding() {
        val plain = "vault index".toByteArray()
        val blob = VaultCrypto.encryptBytes(plain, masterKey, "index-v1")
        assertArrayEquals(plain, VaultCrypto.decryptBytes(blob, masterKey, "index-v1"))
        assertFalse(blob.containsSubsequence(plain))
        assertThrows<Exception> { VaultCrypto.decryptBytes(blob, masterKey, "index-v2") }
        assertThrows<Exception> { VaultCrypto.decryptBytes(blob, VaultCrypto.newMasterKey(), "index-v1") }
        val tampered = blob.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows<Exception> { VaultCrypto.decryptBytes(tampered, masterKey, "index-v1") }
        // Empty plaintext works too.
        val empty = VaultCrypto.encryptBytes(ByteArray(0), masterKey, "empty")
        assertEquals(0, VaultCrypto.decryptBytes(empty, masterKey, "empty").size)
    }

    // ---- Vault file streams ----------------------------------------------

    @Test
    fun smallFileRoundTripAndMeta() {
        val plain = Random(1).nextBytes(1234)
        val meta = metaFor(plain)
        val blob = encrypt(plain, meta)
        val (decrypted, decryptedMeta) = decrypt(blob)
        assertArrayEquals(plain, decrypted)
        assertEquals(meta, decryptedMeta)
        // Metadata (name, album, original path) must not appear in plaintext.
        assertFalse(blob.containsSubsequence(meta.name.toByteArray(Charsets.UTF_8)))
        assertFalse(blob.containsSubsequence(meta.originalPath.toByteArray(Charsets.UTF_8)))
        assertFalse(blob.containsSubsequence(meta.album.toByteArray(Charsets.UTF_8)))
        // readMeta alone returns the same metadata.
        assertEquals(meta, VaultCrypto.readMeta(ByteArrayInputStream(blob), masterKey))
    }

    @Test
    fun multiChunkRoundTrip() {
        val plain = Random(2).nextBytes(chunk * 2 + 12_345)
        val meta = metaFor(plain, name = "video.mp4")
        val blob = encrypt(plain, meta)
        // header + plaintext + one 16-byte tag per chunk (3 chunks)
        assertEquals(headerLength(blob) + plain.size + 3 * 16, blob.size)
        val (decrypted, decryptedMeta) = decrypt(blob)
        assertArrayEquals(plain, decrypted)
        assertEquals(meta, decryptedMeta)
    }

    @Test
    fun exactlyOneChunkAndChunkBoundaryRoundTrip() {
        for (size in listOf(chunk - 1, chunk, chunk + 1)) {
            val plain = Random(size).nextBytes(size)
            val (decrypted, _) = decrypt(encrypt(plain))
            assertArrayEquals("size $size", plain, decrypted)
        }
    }

    @Test
    fun emptyFileRoundTrip() {
        val plain = ByteArray(0)
        val meta = metaFor(plain, name = "empty.bin")
        val blob = encrypt(plain, meta)
        // Header + one zero-length final chunk (tag only).
        assertEquals(headerLength(blob) + 16, blob.size)
        val (decrypted, decryptedMeta) = decrypt(blob)
        assertEquals(0, decrypted.size)
        assertEquals(meta, decryptedMeta)
    }

    @Test
    fun wrongMasterKeyThrows() {
        val blob = encrypt(Random(3).nextBytes(5000))
        val other = VaultCrypto.newMasterKey()
        assertThrows<Exception> { decrypt(blob, other) }
        assertThrows<Exception> { VaultCrypto.readMeta(ByteArrayInputStream(blob), other) }
    }

    @Test
    fun tamperedChunkThrows() {
        val plain = Random(4).nextBytes(chunk + 100)
        val blob = encrypt(plain)
        val start = headerLength(blob)
        // Flip a byte in the first chunk and in the last chunk's tag.
        val tamperedFirst = blob.copyOf().also { it[start + 10] = (it[start + 10].toInt() xor 1).toByte() }
        assertThrows<Exception> { decrypt(tamperedFirst) }
        val tamperedLast = blob.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows<Exception> { decrypt(tamperedLast) }
    }

    @Test
    fun tamperedHeaderAndMetadataThrow() {
        val blob = encrypt(Random(5).nextBytes(5000))
        // Magic.
        val badMagic = blob.copyOf().also { it[0] = 'X'.code.toByte() }
        assertThrows<Exception> { decrypt(badMagic) }
        // Wrapped file key region.
        val badWrappedKey = blob.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }
        assertThrows<Exception> { decrypt(badWrappedKey) }
        // Chunk nonce base (bound via metadata AAD).
        val badBase = blob.copyOf().also { it[6] = (it[6].toInt() xor 1).toByte() }
        assertThrows<Exception> { decrypt(badBase) }
        // Encrypted metadata ciphertext.
        val metaStart = headerLength(blob) - 20
        val badMeta = blob.copyOf().also { it[metaStart] = (it[metaStart].toInt() xor 1).toByte() }
        assertThrows<Exception> { decrypt(badMeta) }
        assertThrows<Exception> { VaultCrypto.readMeta(ByteArrayInputStream(badMeta), masterKey) }
    }

    @Test
    fun truncatedAndExtendedFilesThrow() {
        val plain = Random(6).nextBytes(chunk + 100)
        val blob = encrypt(plain)
        assertThrows<Exception> { decrypt(blob.copyOf(blob.size - 10)) }
        assertThrows<Exception> { decrypt(blob.copyOf(headerLength(blob))) } // header only
        assertThrows<Exception> { decrypt(blob.copyOf(20)) } // inside header
        assertThrows<Exception> { decrypt(ByteArray(0)) }
        assertThrows<Exception> { decrypt(blob + byteArrayOf(0)) } // trailing garbage
    }

    @Test
    fun reorderedChunksThrow() {
        val plain = Random(7).nextBytes(chunk * 3)
        val blob = encrypt(plain)
        val start = headerLength(blob)
        val chunkCipherLen = chunk + 16
        val swapped = blob.copyOf()
        System.arraycopy(blob, start, swapped, start + chunkCipherLen, chunkCipherLen)
        System.arraycopy(blob, start + chunkCipherLen, swapped, start, chunkCipherLen)
        assertThrows<Exception> { decrypt(swapped) }
    }

    @Test
    fun encryptRejectsMetaMismatch() {
        val plain = Random(8).nextBytes(1000)
        val wrongSha = metaFor(plain).copy(sha256 = sha256Hex("other".toByteArray()))
        assertThrows<IllegalArgumentException> { encrypt(plain, wrongSha) }
        val wrongSize = metaFor(plain).copy(sizeBytes = plain.size + 1L)
        assertThrows<IllegalArgumentException> { encrypt(plain, wrongSize) }
        val badShaFormat = metaFor(plain).copy(sha256 = "xyz")
        assertThrows<IllegalArgumentException> { encrypt(plain, badShaFormat) }
    }

    // ---- VaultDecryptor ----------------------------------------------------

    private fun tempVaultFile(blob: ByteArray): File {
        val file = File.createTempFile("vault-test", ".tvlt")
        file.deleteOnExit()
        file.writeBytes(blob)
        return file
    }

    @Test
    fun decryptorRandomAccess() {
        val plain = Random(9).nextBytes(chunk * 2 + 12_345)
        val meta = metaFor(plain, name = "movie.mkv")
        val file = tempVaultFile(encrypt(plain, meta))
        VaultDecryptor(file, masterKey).use { decryptor ->
            assertEquals(meta, decryptor.meta)
            assertEquals(plain.size.toLong(), decryptor.length)

            // Read from the middle.
            val middle = ByteArray(1000)
            assertEquals(1000, decryptor.readAt(50_000, middle, 0, 1000))
            assertArrayEquals(plain.copyOfRange(50_000, 51_000), middle)

            // Read across a chunk boundary, into a non-zero buffer offset.
            val spanning = ByteArray(2000)
            val from = chunk - 500L
            assertEquals(1000, decryptor.readAt(from, spanning, 500, 1000))
            assertArrayEquals(
                plain.copyOfRange(from.toInt(), from.toInt() + 1000),
                spanning.copyOfRange(500, 1500),
            )

            // Read across the second boundary too (cache replacement).
            val second = ByteArray(100)
            assertEquals(100, decryptor.readAt(chunk * 2L - 50, second, 0, 100))
            assertArrayEquals(plain.copyOfRange(chunk * 2 - 50, chunk * 2 + 50), second)

            // Short read at EOF, then -1 at and past EOF.
            val tail = ByteArray(1000)
            assertEquals(345, decryptor.readAt(plain.size - 345L, tail, 0, 1000))
            assertArrayEquals(plain.copyOfRange(plain.size - 345, plain.size), tail.copyOf(345))
            assertEquals(-1, decryptor.readAt(plain.size.toLong(), tail, 0, 1000))
            assertEquals(-1, decryptor.readAt(plain.size + 1000L, tail, 0, 1000))
            assertEquals(0, decryptor.readAt(0, tail, 0, 0))

            // Whole file through small sequential reads.
            val whole = ByteArrayOutputStream()
            val buffer = ByteArray(7777)
            var position = 0L
            while (true) {
                val read = decryptor.readAt(position, buffer, 0, buffer.size)
                if (read < 0) break
                whole.write(buffer, 0, read)
                position += read
            }
            assertArrayEquals(plain, whole.toByteArray())
        }
        file.delete()
    }

    @Test
    fun decryptorEmptyFileAndClose() {
        val plain = ByteArray(0)
        val file = tempVaultFile(encrypt(plain, metaFor(plain, name = "empty.bin")))
        val decryptor = VaultDecryptor(file, masterKey)
        assertEquals(0L, decryptor.length)
        assertEquals(-1, decryptor.readAt(0, ByteArray(10), 0, 10))
        decryptor.close()
        decryptor.close() // idempotent
        assertThrows<IllegalStateException> { decryptor.readAt(0, ByteArray(10), 0, 10) }
        file.delete()
    }

    @Test
    fun decryptorRejectsWrongKeyTruncatedAndTampered() {
        val plain = Random(10).nextBytes(chunk + 100)
        val blob = encrypt(plain)

        val wrongKeyFile = tempVaultFile(blob)
        assertThrows<Exception> { VaultDecryptor(wrongKeyFile, VaultCrypto.newMasterKey()) }
        wrongKeyFile.delete()

        val truncatedFile = tempVaultFile(blob.copyOf(blob.size - 10))
        assertThrows<Exception> { VaultDecryptor(truncatedFile, masterKey) }
        truncatedFile.delete()

        // Tampered chunk: construction succeeds (length matches) but the
        // read of that chunk fails authentication.
        val start = headerLength(blob)
        val tampered = blob.copyOf().also { it[start + 5] = (it[start + 5].toInt() xor 1).toByte() }
        val tamperedFile = tempVaultFile(tampered)
        VaultDecryptor(tamperedFile, masterKey).use { decryptor ->
            assertThrows<Exception> { decryptor.readAt(0, ByteArray(100), 0, 100) }
            // The untouched second chunk still reads fine.
            val second = ByteArray(50)
            assertEquals(50, decryptor.readAt(chunk.toLong(), second, 0, 50))
            assertArrayEquals(plain.copyOfRange(chunk, chunk + 50), second)
        }
        tamperedFile.delete()
    }
}
