package app.televault.vault

/**
 * Argon2id (RFC 9106, version 0x13) in pure Kotlin/JVM.
 *
 * Source: copied from the Aaral project
 * (`aaral/android/app/src/main/kotlin/app/aaral/vault/crypto/Argon2id.kt`,
 * same author) with only the package changed to `app.televault.vault`;
 * the implementation is otherwise unmodified.
 *
 * No Android or native dependencies: Blake2b and the variable-length
 * hash H' are implemented here as well, so this file is unit-testable
 * on the JVM without a vetted native library. No secret key or
 * associated data is supported (both are empty, as in the RFC 9106
 * recommended profile).
 *
 * Lanes are filled sequentially slice by slice. That is equivalent to
 * the parallel definition: within one slice, a segment only ever
 * references blocks from earlier slices of other lanes (or its own
 * lane), never another lane's current slice.
 *
 * The caller's [password] and [salt] arrays are read in place, never
 * copied and never modified; the caller remains responsible for
 * zeroizing them. All internal memory blocks and scratch state are
 * zeroized before returning, including on failure.
 */
object Argon2id {

    private const val VERSION = 0x13
    private const val TYPE_ID = 2
    private const val SYNC_POINTS = 4
    private const val BLOCK_WORDS = 128 // 1024-byte blocks as 64-bit words
    private const val BLOCK_BYTES = 1024

    /**
     * Derives [hashLen] bytes from [password] and [salt].
     *
     * @param timeCost number of passes (t), at least 1
     * @param memoryKiB memory usage in kibibytes (m). Following the
     *   reference implementation, values below `8 * parallelism` are
     *   raised to that minimum and the block count is rounded down to
     *   a whole number of segments, so pass a multiple of
     *   `4 * parallelism` to use exactly the requested memory.
     * @param parallelism number of lanes (p), at least 1
     * @param hashLen output length in bytes, at least 4
     */
    fun hash(
        password: ByteArray,
        salt: ByteArray,
        timeCost: Int,
        memoryKiB: Int,
        parallelism: Int,
        hashLen: Int,
    ): ByteArray {
        require(timeCost >= 1) { "timeCost must be at least 1" }
        require(parallelism >= 1) { "parallelism must be at least 1" }
        require(memoryKiB >= 1) { "memoryKiB must be at least 1" }
        require(hashLen >= 4) { "hashLen must be at least 4" }
        require(salt.isNotEmpty()) { "salt must not be empty" }

        // Segment length in blocks; total memory is segmentLength * 4 * p.
        val minBlocks = 2L * SYNC_POINTS * parallelism
        val requestedBlocks = maxOf(memoryKiB.toLong(), minBlocks)
        val segmentLengthLong = requestedBlocks / (parallelism.toLong() * SYNC_POINTS)
        val totalBlocksLong = segmentLengthLong * parallelism * SYNC_POINTS
        require(segmentLengthLong in 1..Int.MAX_VALUE / BLOCK_WORDS) {
            "memoryKiB too large"
        }
        val segmentLength = segmentLengthLong.toInt()
        val laneLength = segmentLength * SYNC_POINTS
        val totalBlocks = totalBlocksLong.toInt()

        val memory = LongArray(totalBlocks * BLOCK_WORDS)
        // Scratch blocks, reused for every compression to avoid GC churn
        // in the memory-hard loop.
        val blockR = LongArray(BLOCK_WORDS)
        val blockZ = LongArray(BLOCK_WORDS)
        val zeroBlock = LongArray(BLOCK_WORDS)
        val inputBlock = LongArray(BLOCK_WORDS)
        val addressBlock = LongArray(BLOCK_WORDS)
        var h0: ByteArray? = null
        try {
            h0 = initialHash(password, salt, timeCost, memoryKiB, parallelism, hashLen)

            // First two blocks of every lane:
            // B[i][0] = H'(H0 || LE32(0) || LE32(i)), B[i][1] likewise.
            val seed = ByteArray(64 + 4 + 4)
            try {
                System.arraycopy(h0, 0, seed, 0, 64)
                for (lane in 0 until parallelism) {
                    putLe32(seed, 68, lane)
                    for (index in 0..1) {
                        putLe32(seed, 64, index)
                        val blockBytes = hPrime(seed, BLOCK_BYTES)
                        try {
                            loadBlock(blockBytes, memory, (lane * laneLength + index) * BLOCK_WORDS)
                        } finally {
                            blockBytes.fill(0)
                        }
                    }
                }
            } finally {
                seed.fill(0)
            }

            for (pass in 0 until timeCost) {
                for (slice in 0 until SYNC_POINTS) {
                    for (lane in 0 until parallelism) {
                        fillSegment(
                            memory = memory,
                            pass = pass,
                            slice = slice,
                            lane = lane,
                            timeCost = timeCost,
                            parallelism = parallelism,
                            segmentLength = segmentLength,
                            laneLength = laneLength,
                            totalBlocks = totalBlocks,
                            blockR = blockR,
                            blockZ = blockZ,
                            zeroBlock = zeroBlock,
                            inputBlock = inputBlock,
                            addressBlock = addressBlock,
                        )
                    }
                }
            }

            // XOR the last block of every lane, then H' to the tag length.
            val finalBlock = LongArray(BLOCK_WORDS)
            try {
                for (lane in 0 until parallelism) {
                    val offset = (lane * laneLength + laneLength - 1) * BLOCK_WORDS
                    for (i in 0 until BLOCK_WORDS) {
                        finalBlock[i] = finalBlock[i] xor memory[offset + i]
                    }
                }
                val finalBytes = ByteArray(BLOCK_BYTES)
                try {
                    storeBlock(finalBlock, finalBytes)
                    return hPrime(finalBytes, hashLen)
                } finally {
                    finalBytes.fill(0)
                }
            } finally {
                finalBlock.fill(0)
            }
        } finally {
            memory.fill(0)
            blockR.fill(0)
            blockZ.fill(0)
            inputBlock.fill(0)
            addressBlock.fill(0)
            h0?.fill(0)
        }
    }

    /** H0 = Blake2b-512 over the parameter block (RFC 9106 section 3.2.1). */
    private fun initialHash(
        password: ByteArray,
        salt: ByteArray,
        timeCost: Int,
        memoryKiB: Int,
        parallelism: Int,
        hashLen: Int,
    ): ByteArray {
        val blake = Blake2b(64)
        try {
            // parallelism, tag length, memory size, passes, version, type,
            // then length-prefixed password and salt, then empty secret
            // key and empty associated data. The password and salt are fed
            // straight from the caller's arrays, never copied.
            blake.updateLe32(parallelism)
            blake.updateLe32(hashLen)
            blake.updateLe32(memoryKiB)
            blake.updateLe32(timeCost)
            blake.updateLe32(VERSION)
            blake.updateLe32(TYPE_ID)
            blake.updateLe32(password.size)
            blake.update(password)
            blake.updateLe32(salt.size)
            blake.update(salt)
            blake.updateLe32(0) // secret key length
            blake.updateLe32(0) // associated data length
            return blake.digest()
        } finally {
            blake.zeroize()
        }
    }

    private fun fillSegment(
        memory: LongArray,
        pass: Int,
        slice: Int,
        lane: Int,
        timeCost: Int,
        parallelism: Int,
        segmentLength: Int,
        laneLength: Int,
        totalBlocks: Int,
        blockR: LongArray,
        blockZ: LongArray,
        zeroBlock: LongArray,
        inputBlock: LongArray,
        addressBlock: LongArray,
    ) {
        // Argon2id: data-independent addressing for the first half of the
        // first pass, data-dependent afterwards.
        val dataIndependent = pass == 0 && slice < SYNC_POINTS / 2
        var startingIndex = 0
        if (dataIndependent) {
            inputBlock.fill(0)
            inputBlock[0] = pass.toLong()
            inputBlock[1] = lane.toLong()
            inputBlock[2] = slice.toLong()
            inputBlock[3] = totalBlocks.toLong()
            inputBlock[4] = timeCost.toLong()
            inputBlock[5] = TYPE_ID.toLong()
            // inputBlock[6] is the address counter, bumped per generation.
            if (pass == 0 && slice == 0) {
                startingIndex = 2
                nextAddresses(addressBlock, inputBlock, zeroBlock, blockR, blockZ)
            }
        } else if (pass == 0 && slice == 0) {
            startingIndex = 2
        }

        val laneBase = lane * laneLength
        for (index in startingIndex until segmentLength) {
            val currIndex = slice * segmentLength + index
            val prevIndex = if (currIndex == 0) laneLength - 1 else currIndex - 1

            val pseudoRand: Long
            if (dataIndependent) {
                if (index % BLOCK_WORDS == 0) {
                    nextAddresses(addressBlock, inputBlock, zeroBlock, blockR, blockZ)
                }
                pseudoRand = addressBlock[index % BLOCK_WORDS]
            } else {
                pseudoRand = memory[(laneBase + prevIndex) * BLOCK_WORDS]
            }

            var refLane = ((pseudoRand ushr 32) % parallelism).toInt()
            if (pass == 0 && slice == 0) refLane = lane
            val refIndex = indexAlpha(
                pass = pass,
                slice = slice,
                index = index,
                sameLane = refLane == lane,
                pseudoRandLow = pseudoRand and 0xFFFF_FFFFL,
                segmentLength = segmentLength,
                laneLength = laneLength,
            )

            // Version 0x13: blocks are XORed with their previous contents
            // on every pass after the first.
            fillBlock(
                memory = memory,
                prevOffset = (laneBase + prevIndex) * BLOCK_WORDS,
                refOffset = (refLane * laneLength + refIndex) * BLOCK_WORDS,
                currOffset = (laneBase + currIndex) * BLOCK_WORDS,
                withXor = pass != 0,
                blockR = blockR,
                blockZ = blockZ,
            )
        }
    }

    /** Generates the next address block: G(zero, G(zero, inputBlock)). */
    private fun nextAddresses(
        addressBlock: LongArray,
        inputBlock: LongArray,
        zeroBlock: LongArray,
        blockR: LongArray,
        blockZ: LongArray,
    ) {
        inputBlock[6]++
        compressInto(zeroBlock, 0, inputBlock, 0, addressBlock, 0, blockR, blockZ)
        compressInto(zeroBlock, 0, addressBlock, 0, addressBlock, 0, blockR, blockZ)
    }

    /** Reference block index within its lane (RFC 9106 section 3.2.1). */
    private fun indexAlpha(
        pass: Int,
        slice: Int,
        index: Int,
        sameLane: Boolean,
        pseudoRandLow: Long,
        segmentLength: Int,
        laneLength: Int,
    ): Int {
        val referenceAreaSize: Long = if (pass == 0) {
            if (slice == 0) {
                (index - 1).toLong()
            } else if (sameLane) {
                (slice * segmentLength + index - 1).toLong()
            } else {
                (slice * segmentLength + if (index == 0) -1 else 0).toLong()
            }
        } else {
            if (sameLane) {
                (laneLength - segmentLength + index - 1).toLong()
            } else {
                (laneLength - segmentLength + if (index == 0) -1 else 0).toLong()
            }
        }

        var relativePosition = pseudoRandLow
        relativePosition = (relativePosition * relativePosition) ushr 32
        relativePosition =
            referenceAreaSize - 1 - ((referenceAreaSize * relativePosition) ushr 32)

        var startPosition = 0L
        if (pass != 0) {
            startPosition = if (slice == SYNC_POINTS - 1) {
                0L
            } else {
                ((slice + 1) * segmentLength).toLong()
            }
        }
        return ((startPosition + relativePosition) % laneLength).toInt()
    }

    /**
     * Compression function G over memory blocks:
     * R = prev xor ref, Z = P(R) (Blake2 round on rows then columns),
     * curr = Z xor R (xor old curr when [withXor]).
     */
    private fun fillBlock(
        memory: LongArray,
        prevOffset: Int,
        refOffset: Int,
        currOffset: Int,
        withXor: Boolean,
        blockR: LongArray,
        blockZ: LongArray,
    ) {
        for (i in 0 until BLOCK_WORDS) {
            blockR[i] = memory[prevOffset + i] xor memory[refOffset + i]
        }
        System.arraycopy(blockR, 0, blockZ, 0, BLOCK_WORDS)
        permute(blockZ)
        if (withXor) {
            for (i in 0 until BLOCK_WORDS) {
                memory[currOffset + i] = blockZ[i] xor blockR[i] xor memory[currOffset + i]
            }
        } else {
            for (i in 0 until BLOCK_WORDS) {
                memory[currOffset + i] = blockZ[i] xor blockR[i]
            }
        }
    }

    /** Same compression as [fillBlock], between standalone blocks. */
    private fun compressInto(
        x: LongArray,
        xOffset: Int,
        y: LongArray,
        yOffset: Int,
        out: LongArray,
        outOffset: Int,
        blockR: LongArray,
        blockZ: LongArray,
    ) {
        for (i in 0 until BLOCK_WORDS) {
            blockR[i] = x[xOffset + i] xor y[yOffset + i]
        }
        System.arraycopy(blockR, 0, blockZ, 0, BLOCK_WORDS)
        permute(blockZ)
        for (i in 0 until BLOCK_WORDS) {
            out[outOffset + i] = blockZ[i] xor blockR[i]
        }
    }

    /** Permutation P: Blake2 round applied to the 8 rows, then 8 columns. */
    private fun permute(block: LongArray) {
        for (row in 0 until 8) {
            val base = row * 16
            blakeRound(block) { base + it }
        }
        for (col in 0 until 8) {
            // Column words: 2*col, 2*col+1, 2*col+16, 2*col+17, ...
            blakeRound(block) { (it / 2) * 16 + 2 * col + (it % 2) }
        }
    }

    /**
     * One Blake2 round over 16 words selected by [idx] (positions
     * 0..15), with the BlaMka multiplication-hardened G function.
     */
    private inline fun blakeRound(v: LongArray, idx: (Int) -> Int) {
        g(v, idx(0), idx(4), idx(8), idx(12))
        g(v, idx(1), idx(5), idx(9), idx(13))
        g(v, idx(2), idx(6), idx(10), idx(14))
        g(v, idx(3), idx(7), idx(11), idx(15))
        g(v, idx(0), idx(5), idx(10), idx(15))
        g(v, idx(1), idx(6), idx(11), idx(12))
        g(v, idx(2), idx(7), idx(8), idx(13))
        g(v, idx(3), idx(4), idx(9), idx(14))
    }

    private fun fBlaMka(x: Long, y: Long): Long =
        x + y + 2L * (x and 0xFFFF_FFFFL) * (y and 0xFFFF_FFFFL)

    private fun g(v: LongArray, a: Int, b: Int, c: Int, d: Int) {
        v[a] = fBlaMka(v[a], v[b])
        v[d] = (v[d] xor v[a]).rotateRight(32)
        v[c] = fBlaMka(v[c], v[d])
        v[b] = (v[b] xor v[c]).rotateRight(24)
        v[a] = fBlaMka(v[a], v[b])
        v[d] = (v[d] xor v[a]).rotateRight(16)
        v[c] = fBlaMka(v[c], v[d])
        v[b] = (v[b] xor v[c]).rotateRight(63)
    }

    /**
     * Variable-length hash H' (RFC 9106 section 3.2.2): Blake2b with the
     * output length prefixed, chained in 32-byte pieces above 64 bytes.
     */
    private fun hPrime(input: ByteArray, outLen: Int): ByteArray {
        val out = ByteArray(outLen)
        if (outLen <= 64) {
            val blake = Blake2b(outLen)
            try {
                blake.updateLe32(outLen)
                blake.update(input)
                System.arraycopy(blake.digest(), 0, out, 0, outLen)
            } finally {
                blake.zeroize()
            }
            return out
        }
        var v = ByteArray(0)
        try {
            val first = Blake2b(64)
            try {
                first.updateLe32(outLen)
                first.update(input)
                v = first.digest()
            } finally {
                first.zeroize()
            }
            System.arraycopy(v, 0, out, 0, 32)
            var produced = 32
            while (outLen - produced > 64) {
                val next = blake2b64(v)
                v.fill(0)
                v = next
                System.arraycopy(v, 0, out, produced, 32)
                produced += 32
            }
            // Final piece: H^(outLen - 32r)(V_r), hashing the last
            // chaining block directly at the remaining length.
            val lastLen = outLen - produced
            val last = Blake2b(lastLen)
            try {
                last.update(v)
                System.arraycopy(last.digest(), 0, out, produced, lastLen)
            } finally {
                last.zeroize()
            }
            return out
        } finally {
            v.fill(0)
        }
    }

    private fun blake2b64(input: ByteArray): ByteArray {
        val blake = Blake2b(64)
        try {
            blake.update(input)
            return blake.digest()
        } finally {
            blake.zeroize()
        }
    }

    private fun putLe32(out: ByteArray, offset: Int, value: Int) {
        out[offset] = value.toByte()
        out[offset + 1] = (value ushr 8).toByte()
        out[offset + 2] = (value ushr 16).toByte()
        out[offset + 3] = (value ushr 24).toByte()
    }

    private fun loadBlock(bytes: ByteArray, memory: LongArray, offset: Int) {
        for (i in 0 until BLOCK_WORDS) {
            var word = 0L
            for (j in 7 downTo 0) {
                word = (word shl 8) or (bytes[i * 8 + j].toLong() and 0xFF)
            }
            memory[offset + i] = word
        }
    }

    private fun storeBlock(block: LongArray, out: ByteArray) {
        for (i in 0 until BLOCK_WORDS) {
            var word = block[i]
            for (j in 0 until 8) {
                out[i * 8 + j] = word.toByte()
                word = word ushr 8
            }
        }
    }

    /**
     * Blake2b (RFC 7693), unkeyed, sequential mode, digest length
     * 1..64 bytes. State is zeroized by [zeroize] after use.
     */
    private class Blake2b(private val digestLen: Int) {
        private val h = IV.copyOf()
        private val buffer = ByteArray(128)
        private var bufferLen = 0
        private var bytesCompressed = 0L

        init {
            require(digestLen in 1..64) { "digestLen must be in 1..64" }
            // Parameter block: digest length, key length 0, fanout 1, depth 1.
            h[0] = h[0] xor 0x0101_0000L xor digestLen.toLong()
        }

        fun update(data: ByteArray) {
            var offset = 0
            while (offset < data.size) {
                if (bufferLen == buffer.size) {
                    bytesCompressed += buffer.size
                    compress(buffer, bytesCompressed, last = false)
                    bufferLen = 0
                }
                val take = minOf(buffer.size - bufferLen, data.size - offset)
                System.arraycopy(data, offset, buffer, bufferLen, take)
                bufferLen += take
                offset += take
            }
        }

        fun updateLe32(value: Int) {
            val bytes = byteArrayOf(
                value.toByte(),
                (value ushr 8).toByte(),
                (value ushr 16).toByte(),
                (value ushr 24).toByte(),
            )
            update(bytes)
            bytes.fill(0)
        }

        fun digest(): ByteArray {
            bytesCompressed += bufferLen
            buffer.fill(0, bufferLen, buffer.size)
            compress(buffer, bytesCompressed, last = true)
            val full = ByteArray(64)
            for (i in 0 until 8) {
                var word = h[i]
                for (j in 0 until 8) {
                    full[i * 8 + j] = word.toByte()
                    word = word ushr 8
                }
            }
            val out = full.copyOf(digestLen)
            full.fill(0)
            return out
        }

        fun zeroize() {
            h.fill(0)
            buffer.fill(0)
            bufferLen = 0
            bytesCompressed = 0
        }

        private fun compress(block: ByteArray, counter: Long, last: Boolean) {
            val m = LongArray(16)
            val v = LongArray(16)
            try {
                for (i in 0 until 16) {
                    var word = 0L
                    for (j in 7 downTo 0) {
                        word = (word shl 8) or (block[i * 8 + j].toLong() and 0xFF)
                    }
                    m[i] = word
                }
                System.arraycopy(h, 0, v, 0, 8)
                System.arraycopy(IV, 0, v, 8, 8)
                v[12] = v[12] xor counter
                // v[13] ^= counter high bits; inputs here never reach 2^64.
                if (last) v[14] = v[14].inv()

                for (round in 0 until 12) {
                    val s = SIGMA[round % 10]
                    mix(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
                    mix(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
                    mix(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
                    mix(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
                    mix(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
                    mix(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
                    mix(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
                    mix(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
                }
                for (i in 0 until 8) {
                    h[i] = h[i] xor v[i] xor v[i + 8]
                }
            } finally {
                m.fill(0)
                v.fill(0)
            }
        }

        private fun mix(v: LongArray, a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
            v[a] = v[a] + v[b] + x
            v[d] = (v[d] xor v[a]).rotateRight(32)
            v[c] = v[c] + v[d]
            v[b] = (v[b] xor v[c]).rotateRight(24)
            v[a] = v[a] + v[b] + y
            v[d] = (v[d] xor v[a]).rotateRight(16)
            v[c] = v[c] + v[d]
            v[b] = (v[b] xor v[c]).rotateRight(63)
        }

        companion object {
            private val IV = longArrayOf(
                0x6a09e667f3bcc908uL.toLong(), 0xbb67ae8584caa73buL.toLong(),
                0x3c6ef372fe94f82buL.toLong(), 0xa54ff53a5f1d36f1uL.toLong(),
                0x510e527fade682d1uL.toLong(), 0x9b05688c2b3e6c1fuL.toLong(),
                0x1f83d9abfb41bd6buL.toLong(), 0x5be0cd19137e2179uL.toLong(),
            )
            private val SIGMA = arrayOf(
                intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
                intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
                intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
                intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
                intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
                intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
                intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
                intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
                intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
                intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
            )
        }
    }
}
