package app.televault.vault

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Metadata of one vault file. Every field is stored encrypted inside the
 * file header (see [VaultCrypto]); nothing here ever appears in plaintext
 * in an encrypted vault file.
 *
 * [sha256] is the lowercase hex SHA-256 of the plaintext, [sizeBytes] its
 * exact length. Both must be correct when encrypting: [VaultCrypto]
 * verifies them against the streamed plaintext and refuses to produce a
 * file whose metadata does not match its contents.
 */
data class VaultFileMeta(
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256: String,
    val createdAtMs: Long,
    val album: String = "",
    val relativePath: String = "",
    val durationSeconds: Int = 0,
    val originalPath: String = "",
)

/**
 * Encryption core for the TeleVault vault (Phase 4).
 *
 * Keys: a random 256-bit master key ([newMasterKey]) is wrapped separately
 * under the user's PIN and under a recovery key ([wrapMasterKey] /
 * [unwrapMasterKey], Argon2id + AES-256-GCM). Each file gets its own random
 * per-file key, wrapped by the master key in the file header, so changing
 * the PIN only re-wraps the master key and never touches file data.
 *
 * Vault file format v1 (all integers big-endian):
 * ```
 * header:
 *   magic "TVLT" (4) | version (1) | chunk nonce base (8, random)
 *   | metadata nonce (12, random)
 *   | wrapped file key: wrap nonce (12) + AES-256-GCM(master, fileKey) (48)
 *   | metadata ciphertext length (4)
 *   | metadata ciphertext: AES-256-GCM(fileKey, encoded VaultFileMeta)
 * chunks, each AES-256-GCM(fileKey) with nonce = base (8) || chunk index (4):
 *   chunk i ciphertext = plaintext chunk (256 KiB, last may be shorter,
 *   an empty file has one zero-length chunk) + 16-byte GCM tag
 * ```
 * The metadata AAD covers every header byte before the metadata
 * ciphertext, and each chunk's AAD is
 * `domain || SHA-256(header) || chunk index || final flag || plaintext length`,
 * so reordering, truncating, extending or tampering with the header,
 * metadata or any chunk is detected. Chunk ciphertext lengths are derived
 * from the (encrypted) plaintext size, so no lengths are stored in the
 * clear. [decryptStream] additionally verifies the plaintext size and
 * SHA-256 against the metadata.
 *
 * Wrapped master key format v1 (Base64 of):
 * ```
 * magic "TVWK" (4) | version (1) | kdf id (1 = Argon2id)
 *   | time cost (4) | memory KiB (4) | parallelism (1)
 *   | salt length (1) | salt (16, random) | nonce length (1) | nonce (12)
 *   | AES-256-GCM(Argon2id(secret, salt), masterKey) (48)
 * ```
 * with the whole header as AAD. Production parameters are t=3,
 * m=32 MiB, p=1.
 *
 * No key, PIN or recovery key is ever logged. Secret byte arrays created
 * internally are wiped after use; caller-owned arrays (master key, meta)
 * are never modified and remain the caller's responsibility to wipe.
 * [wrapMasterKey]/[unwrapMasterKey] use the secret string exactly as
 * given: a recovery key must be passed through [normalizeRecoveryKey]
 * first (both when wrapping and when unwrapping) so that the form the
 * user types back matches the form that was wrapped.
 *
 * Failures: malformed/truncated data throws [IllegalArgumentException] or
 * [EOFException]; a wrong secret/key, tampered ciphertext or AAD mismatch
 * throws [javax.crypto.AEADBadTagException]; a plaintext hash mismatch
 * throws [GeneralSecurityException]. Streams are never closed by this
 * object; on any exception during [encryptStream]/[decryptStream] the
 * partially written output must be discarded by the caller.
 */
object VaultCrypto {

    /** Plaintext bytes per AES-GCM chunk in a vault file. */
    internal const val CHUNK_SIZE_BYTES = 256 * 1024

    private const val KEY_BYTES = 32
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val SALT_BYTES = 16
    private const val CHUNK_NONCE_BASE_BYTES = 8
    private const val MAX_META_PLAINTEXT_BYTES = 1024 * 1024
    private const val MAX_META_STRING_BYTES = 256 * 1024

    // Production Argon2id parameters for wrapping the master key.
    private const val KDF_TIME_COST = 3
    private const val KDF_MEMORY_KIB = 32 * 1024
    private const val KDF_PARALLELISM = 1

    private val FILE_MAGIC = "TVLT".toByteArray(Charsets.US_ASCII)
    private val WRAP_MAGIC = "TVWK".toByteArray(Charsets.US_ASCII)
    private val BYTES_MAGIC = "TVB1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_WRAP = "TeleVault wrapped master key v1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_FILE_KEY = "TeleVault vault file key v1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_META = "TeleVault vault metadata v1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_CHUNK = "TeleVault vault chunk v1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_BYTES = "TeleVault vault bytes v1".toByteArray(Charsets.US_ASCII)
    private val DOMAIN_RECOVERY = "TeleVault recovery key v1".toByteArray(Charsets.US_ASCII)

    private val random = SecureRandom()

    /** A fresh random 256-bit master key. The caller owns and wipes it. */
    fun newMasterKey(): ByteArray = ByteArray(KEY_BYTES).also { random.nextBytes(it) }

    /**
     * Wraps [masterKey] under [secret] (a PIN, or a normalized recovery
     * key) with Argon2id (t=3, m=32 MiB, p=1, random salt) and AES-256-GCM.
     * Returns a Base64 string safe to store.
     */
    fun wrapMasterKey(masterKey: ByteArray, secret: String): String =
        wrapMasterKey(masterKey, secret, KDF_TIME_COST, KDF_MEMORY_KIB, KDF_PARALLELISM)

    /** Test hook: same as [wrapMasterKey] with cheaper KDF parameters. */
    internal fun wrapMasterKey(
        masterKey: ByteArray,
        secret: String,
        timeCost: Int,
        memoryKiB: Int,
        parallelism: Int,
    ): String {
        requireMasterKey(masterKey)
        require(secret.isNotEmpty()) { "secret must not be empty" }
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val header = ByteArrayOutputStream().apply {
            write(WRAP_MAGIC)
            write(1) // version
            write(1) // kdf id: Argon2id
            writeU32(timeCost)
            writeU32(memoryKiB)
            write(parallelism)
            write(salt.size)
            write(salt)
            write(nonce.size)
            write(nonce)
        }.toByteArray()
        val secretBytes = secret.toByteArray(Charsets.UTF_8)
        var kek: ByteArray? = null
        try {
            kek = Argon2id.hash(secretBytes, salt, timeCost, memoryKiB, parallelism, KEY_BYTES)
            val ciphertext = gcmEncrypt(kek, nonce, masterKey, 0, masterKey.size, DOMAIN_WRAP + header)
            return Base64.getEncoder().encodeToString(header + ciphertext)
        } finally {
            secretBytes.fill(0)
            kek?.fill(0)
        }
    }

    /**
     * Unwraps a [wrapMasterKey] string with [secret]. A wrong secret or any
     * tampering throws (AEADBadTagException / IllegalArgumentException).
     * The caller owns and wipes the returned key.
     */
    fun unwrapMasterKey(wrapped: String, secret: String): ByteArray {
        require(secret.isNotEmpty()) { "secret must not be empty" }
        val blob = Base64.getDecoder().decode(wrapped.trim())
        // magic(4) ver(1) kdf(1) t(4) m(4) p(1) saltLen(1) salt nonceLen(1) nonce ct(48)
        require(blob.size >= 4 + 1 + 1 + 4 + 4 + 1 + 1 + 1 + KEY_BYTES + TAG_BYTES) {
            "wrapped master key too short"
        }
        require(blob.copyOfRange(0, 4).contentEquals(WRAP_MAGIC)) { "bad wrapped master key magic" }
        require(blob[4].toInt() == 1) { "unsupported wrapped master key version" }
        require(blob[5].toInt() == 1) { "unsupported kdf" }
        val timeCost = readU32(blob, 6)
        val memoryKiB = readU32(blob, 10)
        val parallelism = blob[14].toInt() and 0xFF
        // Bound the parameters before running the KDF so a tampered blob
        // cannot force a huge allocation; the AAD check below still
        // rejects any parameter change cryptographically.
        require(timeCost in 1..16) { "kdf time cost out of range" }
        require(memoryKiB in 8..256 * 1024) { "kdf memory out of range" }
        require(parallelism in 1..16) { "kdf parallelism out of range" }
        val saltLen = blob[15].toInt() and 0xFF
        require(saltLen in 8..64) { "salt length out of range" }
        val nonceLenOffset = 16 + saltLen
        require(blob.size > nonceLenOffset) { "wrapped master key truncated" }
        val nonceLen = blob[nonceLenOffset].toInt() and 0xFF
        require(nonceLen == NONCE_BYTES) { "bad nonce length" }
        val headerLen = nonceLenOffset + 1 + nonceLen
        require(blob.size == headerLen + KEY_BYTES + TAG_BYTES) {
            "wrapped master key has wrong length"
        }
        val salt = blob.copyOfRange(16, 16 + saltLen)
        val nonce = blob.copyOfRange(nonceLenOffset + 1, headerLen)
        val header = blob.copyOfRange(0, headerLen)
        val ciphertext = blob.copyOfRange(headerLen, blob.size)
        val secretBytes = secret.toByteArray(Charsets.UTF_8)
        var kek: ByteArray? = null
        try {
            kek = Argon2id.hash(secretBytes, salt, timeCost, memoryKiB, parallelism, KEY_BYTES)
            val masterKey = gcmDecrypt(kek, nonce, ciphertext, DOMAIN_WRAP + header)
            require(masterKey.size == KEY_BYTES) { "unwrapped key has wrong length" }
            return masterKey
        } finally {
            secretBytes.fill(0)
            kek?.fill(0)
        }
    }

    // ---- Recovery key -------------------------------------------------
    //
    // 256 bits of entropy + a 16-bit checksum (first two bytes of
    // SHA-256(domain || payload)), Crockford Base32 encoded into 55
    // symbols shown as 11 groups of 5: XXXXX-XXXXX-...-XXXXX.

    private const val RECOVERY_PAYLOAD_BYTES = 32
    private const val RECOVERY_CHECKSUM_BYTES = 2
    private const val RECOVERY_SYMBOLS = 55
    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** A new recovery key with 256 bits of entropy, in grouped form. */
    fun generateRecoveryKey(): String {
        val payload = ByteArray(RECOVERY_PAYLOAD_BYTES).also { random.nextBytes(it) }
        try {
            return encodeRecoveryKey(payload)
        } finally {
            payload.fill(0)
        }
    }

    /**
     * Canonicalizes a user-typed recovery key: case, spaces and dashes are
     * ignored, and the look-alike letters O/I/L/U are read as 0/1/1/V.
     * Verifies the checksum; throws [IllegalArgumentException] on a wrong
     * length, an invalid character or a checksum mismatch. The returned
     * canonical form is what must be passed to [wrapMasterKey] /
     * [unwrapMasterKey] as the secret.
     */
    fun normalizeRecoveryKey(input: String): String {
        val cleaned = StringBuilder(RECOVERY_SYMBOLS)
        for (ch in input.uppercase(Locale.ROOT)) {
            when {
                ch == '-' || ch.isWhitespace() -> Unit
                ch == 'O' -> cleaned.append('0')
                ch == 'I' || ch == 'L' -> cleaned.append('1')
                ch == 'U' -> cleaned.append('V')
                else -> cleaned.append(ch)
            }
        }
        require(cleaned.length == RECOVERY_SYMBOLS) { "recovery key has wrong length" }
        val data = decodeBase32(cleaned.toString())
        try {
            require(data.size == RECOVERY_PAYLOAD_BYTES + RECOVERY_CHECKSUM_BYTES) {
                "recovery key has wrong length"
            }
            val payload = data.copyOfRange(0, RECOVERY_PAYLOAD_BYTES)
            try {
                val expected = recoveryChecksum(payload)
                val actual = data.copyOfRange(RECOVERY_PAYLOAD_BYTES, data.size)
                require(MessageDigest.isEqual(expected, actual)) {
                    "recovery key checksum mismatch"
                }
                return encodeRecoveryKey(payload)
            } finally {
                payload.fill(0)
            }
        } finally {
            data.fill(0)
        }
    }

    private fun recoveryChecksum(payload: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(DOMAIN_RECOVERY)
        return digest.digest(payload).copyOf(RECOVERY_CHECKSUM_BYTES)
    }

    private fun encodeRecoveryKey(payload: ByteArray): String {
        val data = payload + recoveryChecksum(payload)
        try {
            val symbols = encodeBase32(data)
            check(symbols.length == RECOVERY_SYMBOLS)
            return symbols.chunked(5).joinToString("-")
        } finally {
            data.fill(0)
        }
    }

    private fun encodeBase32(data: ByteArray): String {
        val out = StringBuilder((data.size * 8 + 4) / 5)
        var acc = 0L
        var accBits = 0
        for (byte in data) {
            acc = (acc shl 8) or (byte.toLong() and 0xFF)
            accBits += 8
            while (accBits >= 5) {
                accBits -= 5
                out.append(CROCKFORD[((acc ushr accBits) and 0x1F).toInt()])
            }
            acc = acc and ((1L shl accBits) - 1)
        }
        if (accBits > 0) {
            out.append(CROCKFORD[((acc shl (5 - accBits)) and 0x1F).toInt()])
        }
        return out.toString()
    }

    private fun decodeBase32(symbols: String): ByteArray {
        val out = ByteArrayOutputStream(symbols.length * 5 / 8)
        var acc = 0L
        var accBits = 0
        for (ch in symbols) {
            val value = CROCKFORD.indexOf(ch)
            require(value >= 0) { "invalid character in recovery key" }
            acc = (acc shl 5) or value.toLong()
            accBits += 5
            while (accBits >= 8) {
                accBits -= 8
                out.write(((acc ushr accBits) and 0xFF).toInt())
            }
            acc = acc and ((1L shl accBits) - 1)
        }
        // Leftover bits are padding and must be zero.
        require(acc == 0L) { "recovery key has non-zero padding bits" }
        return out.toByteArray()
    }

    // ---- Small blobs --------------------------------------------------

    /**
     * Encrypts a small [plain] blob under [masterKey], bound to [aad]
     * (e.g. what the blob is for). Format: magic || nonce || ciphertext.
     */
    fun encryptBytes(plain: ByteArray, masterKey: ByteArray, aad: String): ByteArray {
        requireMasterKey(masterKey)
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val ciphertext = gcmEncrypt(masterKey, nonce, plain, 0, plain.size, bytesAad(aad))
        return BYTES_MAGIC + nonce + ciphertext
    }

    /** Decrypts an [encryptBytes] blob; wrong key/AAD/tamper throws. */
    fun decryptBytes(blob: ByteArray, masterKey: ByteArray, aad: String): ByteArray {
        requireMasterKey(masterKey)
        require(blob.size >= BYTES_MAGIC.size + NONCE_BYTES + TAG_BYTES) { "blob too short" }
        require(blob.copyOfRange(0, BYTES_MAGIC.size).contentEquals(BYTES_MAGIC)) { "bad blob magic" }
        val nonce = blob.copyOfRange(BYTES_MAGIC.size, BYTES_MAGIC.size + NONCE_BYTES)
        val ciphertext = blob.copyOfRange(BYTES_MAGIC.size + NONCE_BYTES, blob.size)
        return gcmDecrypt(masterKey, nonce, ciphertext, bytesAad(aad))
    }

    private fun bytesAad(aad: String): ByteArray =
        DOMAIN_BYTES + BYTES_MAGIC + aad.toByteArray(Charsets.UTF_8)

    // ---- Vault files --------------------------------------------------

    /**
     * Encrypts everything readable from [input] into [output] as a vault
     * file with encrypted [meta]. The plaintext size and SHA-256 are
     * verified against [meta] while streaming; on mismatch (or any other
     * failure) this throws and the partial output must be discarded.
     * Neither stream is closed.
     */
    fun encryptStream(
        input: InputStream,
        output: OutputStream,
        masterKey: ByteArray,
        meta: VaultFileMeta,
    ) {
        requireMasterKey(masterKey)
        val metaPlain = encodeMeta(meta) // validates meta before writing anything
        val fileKey = ByteArray(KEY_BYTES).also { random.nextBytes(it) }
        val chunkNonceBase = ByteArray(CHUNK_NONCE_BASE_BYTES).also { random.nextBytes(it) }
        val metaNonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val wrapNonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        var current = ByteArray(CHUNK_SIZE_BYTES)
        var next = ByteArray(CHUNK_SIZE_BYTES)
        try {
            val prefix = ByteArrayOutputStream().apply {
                write(FILE_MAGIC)
                write(1) // version
                write(chunkNonceBase)
                write(metaNonce)
            }.toByteArray()
            val wrappedFileKey = wrapNonce + gcmEncrypt(
                masterKey, wrapNonce, fileKey, 0, fileKey.size, DOMAIN_FILE_KEY + prefix,
            )
            val headerBeforeMeta = ByteArrayOutputStream().apply {
                write(prefix)
                write(wrappedFileKey)
                // Placeholder length, patched below once the ciphertext exists.
                writeU32(0)
            }.toByteArray()
            val metaCiphertext = gcmEncrypt(
                fileKey, metaNonce, metaPlain, 0, metaPlain.size,
                DOMAIN_META + headerBeforeMetaWithLength(headerBeforeMeta, metaPlain.size + TAG_BYTES),
            )
            val header = headerBeforeMetaWithLength(headerBeforeMeta, metaCiphertext.size) +
                metaCiphertext
            val headerHash = sha256(header)
            output.write(header)

            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var index = 0L
            var currentLen = readChunk(input, current)
            while (true) {
                val isFinal: Boolean
                var nextLen = 0
                if (currentLen < CHUNK_SIZE_BYTES) {
                    isFinal = true
                } else {
                    nextLen = readChunk(input, next)
                    isFinal = nextLen == 0
                }
                require(index <= 0xFFFF_FFFFL) { "file too large for vault format" }
                digest.update(current, 0, currentLen)
                total += currentLen
                val ciphertext = gcmEncrypt(
                    fileKey, chunkNonce(chunkNonceBase, index),
                    current, 0, currentLen,
                    chunkAad(headerHash, index, isFinal, currentLen),
                )
                output.write(ciphertext)
                if (isFinal) break
                val swap = current
                current = next
                next = swap
                currentLen = nextLen
                index++
            }
            output.flush()
            require(total == meta.sizeBytes) {
                "plaintext size does not match metadata"
            }
            require(hex(digest.digest()) == meta.sha256.lowercase(Locale.ROOT)) {
                "plaintext sha256 does not match metadata"
            }
        } finally {
            fileKey.fill(0)
            metaPlain.fill(0)
            current.fill(0)
            next.fill(0)
        }
    }

    /**
     * Decrypts a vault file from [input] into [output], verifying every
     * chunk's GCM tag and finally the plaintext size and SHA-256 against
     * the encrypted metadata. Returns the metadata. On any failure this
     * throws and the partial output must be discarded. Neither stream is
     * closed.
     */
    fun decryptStream(
        input: InputStream,
        output: OutputStream,
        masterKey: ByteArray,
    ): VaultFileMeta {
        requireMasterKey(masterKey)
        val header = parseHeader(input, masterKey)
        val ciphertext = ByteArray(CHUNK_SIZE_BYTES + TAG_BYTES)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val chunks = chunkCount(header.meta.sizeBytes)
            for (index in 0 until chunks) {
                val plainLen = chunkPlainLength(header.meta.sizeBytes, index)
                val cipherLen = plainLen + TAG_BYTES
                readExact(input, ciphertext, cipherLen)
                val plain = gcmDecrypt(
                    header.fileKey, chunkNonce(header.chunkNonceBase, index),
                    ciphertext.copyOf(cipherLen),
                    chunkAad(header.headerHash, index, index == chunks - 1, plainLen),
                )
                try {
                    output.write(plain)
                    digest.update(plain)
                    total += plain.size
                } finally {
                    plain.fill(0)
                }
            }
            require(input.read() == -1) { "trailing data after vault file" }
            output.flush()
            if (total != header.meta.sizeBytes ||
                hex(digest.digest()) != header.meta.sha256.lowercase(Locale.ROOT)
            ) {
                throw GeneralSecurityException("vault plaintext does not match its metadata hash")
            }
            return header.meta
        } finally {
            header.fileKey.fill(0)
            ciphertext.fill(0)
        }
    }

    /**
     * Reads and decrypts only the header of a vault file, returning its
     * metadata without touching the content chunks. The stream is left
     * positioned at the first chunk. A wrong master key or tampered header
     * throws.
     */
    fun readMeta(input: InputStream, masterKey: ByteArray): VaultFileMeta {
        requireMasterKey(masterKey)
        val header = parseHeader(input, masterKey)
        header.fileKey.fill(0)
        return header.meta
    }

    // ---- Shared internals (also used by VaultDecryptor) ---------------

    internal class ParsedHeader(
        val meta: VaultFileMeta,
        val fileKey: ByteArray,
        val chunkNonceBase: ByteArray,
        val headerHash: ByteArray,
        val headerLength: Long,
    )

    internal fun parseHeader(input: InputStream, masterKey: ByteArray): ParsedHeader {
        val headerBytes = ByteArrayOutputStream()
        fun readInto(buffer: ByteArray): ByteArray {
            readExact(input, buffer, buffer.size)
            headerBytes.write(buffer)
            return buffer
        }
        val magic = readInto(ByteArray(FILE_MAGIC.size))
        require(magic.contentEquals(FILE_MAGIC)) { "not a vault file" }
        val version = readInto(ByteArray(1))[0].toInt()
        require(version == 1) { "unsupported vault file version" }
        val chunkNonceBase = readInto(ByteArray(CHUNK_NONCE_BASE_BYTES))
        val metaNonce = readInto(ByteArray(NONCE_BYTES))
        val prefix = headerBytes.toByteArray()
        val wrappedFileKey = readInto(ByteArray(NONCE_BYTES + KEY_BYTES + TAG_BYTES))
        val wrapNonce = wrappedFileKey.copyOfRange(0, NONCE_BYTES)
        val fileKey = gcmDecrypt(
            masterKey, wrapNonce,
            wrappedFileKey.copyOfRange(NONCE_BYTES, wrappedFileKey.size),
            DOMAIN_FILE_KEY + prefix,
        )
        try {
            require(fileKey.size == KEY_BYTES) { "wrapped file key has wrong length" }
            val metaLengthBytes = readInto(ByteArray(4))
            val metaCipherLength = readU32(metaLengthBytes, 0)
            require(metaCipherLength in TAG_BYTES..MAX_META_PLAINTEXT_BYTES + TAG_BYTES) {
                "metadata length out of range"
            }
            val headerBeforeMeta = headerBytes.toByteArray()
            val metaCiphertext = readInto(ByteArray(metaCipherLength))
            val metaPlain = gcmDecrypt(
                fileKey, metaNonce, metaCiphertext, DOMAIN_META + headerBeforeMeta,
            )
            val meta = try {
                decodeMeta(metaPlain)
            } finally {
                metaPlain.fill(0)
            }
            val header = headerBytes.toByteArray()
            return ParsedHeader(
                meta = meta,
                fileKey = fileKey,
                chunkNonceBase = chunkNonceBase,
                headerHash = sha256(header),
                headerLength = header.size.toLong(),
            )
        } catch (e: Exception) {
            fileKey.fill(0)
            throw e
        }
    }

    internal fun chunkCount(sizeBytes: Long): Long {
        require(sizeBytes >= 0) { "negative plaintext size" }
        val chunks = if (sizeBytes == 0L) 1 else (sizeBytes + CHUNK_SIZE_BYTES - 1) / CHUNK_SIZE_BYTES
        require(chunks - 1 <= 0xFFFF_FFFFL) { "file too large for vault format" }
        return chunks
    }

    internal fun chunkPlainLength(sizeBytes: Long, index: Long): Int {
        if (sizeBytes == 0L) return 0
        val remaining = sizeBytes - index * CHUNK_SIZE_BYTES
        return minOf(remaining, CHUNK_SIZE_BYTES.toLong()).toInt()
    }

    /** Total on-disk bytes of all chunks for a plaintext of [sizeBytes]. */
    internal fun chunkBytesTotal(sizeBytes: Long): Long =
        sizeBytes + chunkCount(sizeBytes) * TAG_BYTES

    internal fun chunkNonce(base: ByteArray, index: Long): ByteArray {
        val nonce = ByteArray(NONCE_BYTES)
        System.arraycopy(base, 0, nonce, 0, CHUNK_NONCE_BASE_BYTES)
        nonce[8] = (index ushr 24).toByte()
        nonce[9] = (index ushr 16).toByte()
        nonce[10] = (index ushr 8).toByte()
        nonce[11] = index.toByte()
        return nonce
    }

    internal fun chunkAad(
        headerHash: ByteArray,
        index: Long,
        isFinal: Boolean,
        plainLength: Int,
    ): ByteArray {
        val aad = ByteArrayOutputStream()
        aad.write(DOMAIN_CHUNK)
        aad.write(headerHash)
        aad.writeU64(index)
        aad.write(if (isFinal) 1 else 0)
        aad.writeU32(plainLength)
        return aad.toByteArray()
    }

    internal fun gcmDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    private fun gcmEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plain: ByteArray,
        offset: Int,
        length: Int,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain, offset, length)
    }

    private fun headerBeforeMetaWithLength(headerBeforeMeta: ByteArray, metaCipherLength: Int): ByteArray {
        val out = headerBeforeMeta.copyOf()
        val offset = out.size - 4
        out[offset] = (metaCipherLength ushr 24).toByte()
        out[offset + 1] = (metaCipherLength ushr 16).toByte()
        out[offset + 2] = (metaCipherLength ushr 8).toByte()
        out[offset + 3] = metaCipherLength.toByte()
        return out
    }

    // ---- Metadata encoding --------------------------------------------
    //
    // version(1) | name | mimeType | sizeBytes(8) | sha256 | createdAtMs(8)
    // | album | relativePath | durationSeconds(4) | originalPath
    // Strings are u32 length + UTF-8 bytes.

    private fun encodeMeta(meta: VaultFileMeta): ByteArray {
        require(meta.sizeBytes >= 0) { "sizeBytes must not be negative" }
        require(meta.durationSeconds >= 0) { "durationSeconds must not be negative" }
        require(isSha256Hex(meta.sha256)) { "sha256 must be 64 hex characters" }
        val out = ByteArrayOutputStream()
        out.write(1) // metadata version
        out.writeString(meta.name)
        out.writeString(meta.mimeType)
        out.writeU64(meta.sizeBytes)
        out.writeString(meta.sha256.lowercase(Locale.ROOT))
        out.writeU64(meta.createdAtMs)
        out.writeString(meta.album)
        out.writeString(meta.relativePath)
        out.writeU32(meta.durationSeconds)
        out.writeString(meta.originalPath)
        val bytes = out.toByteArray()
        require(bytes.size <= MAX_META_PLAINTEXT_BYTES) { "metadata too large" }
        return bytes
    }

    private fun decodeMeta(bytes: ByteArray): VaultFileMeta {
        val cursor = Cursor(bytes)
        require(cursor.readU8() == 1) { "unsupported metadata version" }
        val name = cursor.readString()
        val mimeType = cursor.readString()
        val sizeBytes = cursor.readI64()
        val sha256 = cursor.readString()
        val createdAtMs = cursor.readI64()
        val album = cursor.readString()
        val relativePath = cursor.readString()
        val durationSeconds = cursor.readI32()
        val originalPath = cursor.readString()
        require(cursor.exhausted()) { "trailing bytes in metadata" }
        require(sizeBytes >= 0) { "negative size in metadata" }
        require(durationSeconds >= 0) { "negative duration in metadata" }
        require(isSha256Hex(sha256)) { "bad sha256 in metadata" }
        return VaultFileMeta(
            name = name,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            createdAtMs = createdAtMs,
            album = album,
            relativePath = relativePath,
            durationSeconds = durationSeconds,
            originalPath = originalPath,
        )
    }

    private class Cursor(private val bytes: ByteArray) {
        private var pos = 0

        fun exhausted(): Boolean = pos == bytes.size

        fun readU8(): Int {
            require(pos < bytes.size) { "metadata truncated" }
            return bytes[pos++].toInt() and 0xFF
        }

        fun readI32(): Int {
            require(bytes.size - pos >= 4) { "metadata truncated" }
            val value = readU32(bytes, pos)
            pos += 4
            return value
        }

        fun readI64(): Long {
            require(bytes.size - pos >= 8) { "metadata truncated" }
            var value = 0L
            repeat(8) { value = (value shl 8) or (bytes[pos++].toLong() and 0xFF) }
            return value
        }

        fun readString(): String {
            val length = readI32()
            require(length in 0..MAX_META_STRING_BYTES) { "metadata string too large" }
            require(bytes.size - pos >= length) { "metadata truncated" }
            val value = String(bytes, pos, length, Charsets.UTF_8)
            pos += length
            return value
        }
    }

    // ---- Small helpers --------------------------------------------------

    private fun requireMasterKey(masterKey: ByteArray) {
        require(masterKey.size == KEY_BYTES) { "master key must be 32 bytes" }
    }

    private fun isSha256Hex(value: String): Boolean =
        value.length == 64 && value.all {
            it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
        }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            out.append(digits[(byte.toInt() ushr 4) and 0xF])
            out.append(digits[byte.toInt() and 0xF])
        }
        return out.toString()
    }

    /** Reads until [buffer] is full or EOF; returns the byte count. */
    private fun readChunk(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return total
    }

    internal fun readExact(input: InputStream, buffer: ByteArray, length: Int) {
        var total = 0
        while (total < length) {
            val read = input.read(buffer, total, length - total)
            if (read < 0) throw EOFException("vault file truncated")
            total += read
        }
    }

    private fun readU32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun ByteArrayOutputStream.writeU32(value: Int) {
        write(value ushr 24)
        write(value ushr 16)
        write(value ushr 8)
        write(value)
    }

    private fun ByteArrayOutputStream.writeU64(value: Long) {
        for (shift in 56 downTo 0 step 8) write((value ushr shift).toInt())
    }

    private fun ByteArrayOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_META_STRING_BYTES) { "metadata string too large" }
        writeU32(bytes.size)
        write(bytes)
    }
}

/**
 * Random-access reader over an encrypted vault [file], for streaming
 * playback without decrypting the whole file. Only the chunk(s) covering a
 * read are decrypted; the most recent chunk is cached in memory and wiped
 * on [close].
 *
 * The file must be complete: its length is checked against the encrypted
 * metadata at construction, so a truncated or extended file throws here
 * rather than mid-playback. [masterKey] is used only during construction
 * and is not retained, so the caller may wipe it afterwards. Reads are
 * synchronized and may be called from multiple threads.
 */
class VaultDecryptor(file: File, masterKey: ByteArray) : Closeable {

    /** Decrypted metadata from the file header. */
    val meta: VaultFileMeta

    /** Plaintext length in bytes. */
    val length: Long

    private val raf: RandomAccessFile
    private val fileKey: ByteArray
    private val chunkNonceBase: ByteArray
    private val headerHash: ByteArray
    private val headerLength: Long
    private var cachedIndex = -1L
    private var cachedPlain: ByteArray? = null
    private var closed = false

    init {
        require(masterKey.size == 32) { "master key must be 32 bytes" }
        raf = RandomAccessFile(file, "r")
        try {
            val sequential = object : InputStream() {
                override fun read(): Int = raf.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = raf.read(b, off, len)
            }
            val header = VaultCrypto.parseHeader(sequential, masterKey)
            meta = header.meta
            length = header.meta.sizeBytes
            fileKey = header.fileKey
            chunkNonceBase = header.chunkNonceBase
            headerHash = header.headerHash
            headerLength = header.headerLength
            val expected = headerLength + VaultCrypto.chunkBytesTotal(length)
            if (raf.length() != expected) {
                header.fileKey.fill(0)
                throw IllegalArgumentException(
                    "vault file length does not match its metadata",
                )
            }
        } catch (e: Exception) {
            raf.close()
            throw e
        }
    }

    /**
     * Reads up to [count] plaintext bytes starting at [position] into
     * [buffer] at [offset], crossing chunk boundaries as needed. Returns
     * the number of bytes read (short only at end of file), or -1 if
     * [position] is at or past the end. A tampered chunk throws.
     */
    @Synchronized
    fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        check(!closed) { "VaultDecryptor is closed" }
        require(position >= 0) { "position must not be negative" }
        require(offset in 0..buffer.size) { "offset out of range" }
        require(count >= 0 && count <= buffer.size - offset) { "count out of range" }
        if (count == 0) return 0
        if (position >= length) return -1
        val toRead = minOf(count.toLong(), length - position).toInt()
        var done = 0
        while (done < toRead) {
            val absolute = position + done
            val index = absolute / VaultCrypto.CHUNK_SIZE_BYTES
            val within = (absolute % VaultCrypto.CHUNK_SIZE_BYTES).toInt()
            val plain = chunkPlain(index)
            val take = minOf(toRead - done, plain.size - within)
            System.arraycopy(plain, within, buffer, offset + done, take)
            done += take
        }
        return toRead
    }

    /** Decrypts (or returns the cached) plaintext of chunk [index]. */
    private fun chunkPlain(index: Long): ByteArray {
        if (index == cachedIndex) cachedPlain?.let { return it }
        val plainLen = VaultCrypto.chunkPlainLength(length, index)
        val cipherLen = plainLen + 16
        val ciphertext = ByteArray(cipherLen)
        raf.seek(headerLength + index * (VaultCrypto.CHUNK_SIZE_BYTES + 16L))
        raf.readFully(ciphertext)
        val plain = VaultCrypto.gcmDecrypt(
            fileKey,
            VaultCrypto.chunkNonce(chunkNonceBase, index),
            ciphertext,
            VaultCrypto.chunkAad(
                headerHash, index,
                index == VaultCrypto.chunkCount(length) - 1, plainLen,
            ),
        )
        cachedPlain?.fill(0)
        cachedIndex = index
        cachedPlain = plain
        return plain
    }

    /** Wipes key material and the cached chunk, and closes the file. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        fileKey.fill(0)
        cachedPlain?.fill(0)
        cachedPlain = null
        cachedIndex = -1
        raf.close()
    }
}
