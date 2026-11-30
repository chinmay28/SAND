package com.sandvault.app.core.vault

import com.github.luben.zstd.Zstd

/**
 * zstd, one frame per chunk (`internal/compress`). The Go side writes with
 * klauspost/compress at level 3 and reads any standard frame; this side
 * writes with the reference library (zstd-jni) at the same level number.
 * The two encoders do not produce the same bytes, and nothing needs them
 * to: a part records its compressed size and every reader accepts every
 * standard frame. The vectors prove both directions.
 */
object Zstd3 {
    const val LEVEL = 3

    fun compress(data: ByteArray): ByteArray = Zstd.compress(data, LEVEL)

    /** [expected] is the chunk's plaintext length, which every part records. */
    fun decompress(data: ByteArray, expected: Int): ByteArray {
        val out = ByteArray(expected)
        val n = Zstd.decompressByteArray(out, 0, expected, data, 0, data.size)
        if (Zstd.isError(n)) throw IllegalStateException("zstd decompression failed: ${Zstd.getErrorName(n)}")
        if (n.toInt() != expected) throw IllegalStateException("chunk decompressed to $n bytes, expected $expected")
        return out
    }
}

/** How one file is cut: `archive.ChunkPlan`. */
data class ChunkPlan(
    val archiveId: ByteArray,
    val filename: String,
    val originalHash: ByteArray,
    val originalSize: Long,
    val chunkSize: Int,
    val chunkCount: Int,
    val scheme: Scheme,
) {
    fun plaintextSize(index: Int): Int {
        require(index in 0 until chunkCount) { "chunk $index out of range: archive has $chunkCount" }
        val offset = index.toLong() * chunkSize
        val remaining = originalSize - offset
        return if (remaining < chunkSize) remaining.toInt() else chunkSize
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 16 shl 20
        const val MAX_CHUNK_COUNT = 1 shl 22

        /** `archive.PlanChunks`. */
        fun of(archiveId: ByteArray, filename: String, hash: ByteArray, size: Long, chunkSize: Int, scheme: Scheme): ChunkPlan {
            require(filename.isNotEmpty()) { "filename must not be empty" }
            require(chunkSize > 0) { "chunk size must not be zero" }
            scheme.check()?.let { throw IllegalArgumentException(it) }
            val count = if (size > 0) (size + chunkSize - 1) / chunkSize else 1L
            require(count <= MAX_CHUNK_COUNT) { "file of $size bytes needs $count chunks of $chunkSize, over the $MAX_CHUNK_COUNT limit" }
            return ChunkPlan(archiveId, filename, hash, size, chunkSize, count.toInt(), scheme)
        }
    }
}

class OpenedShard(val header: SandFile.Header, val meta: SandFile.Metadata, val data: ByteArray) {
    val scheme: Scheme get() = header.scheme
    val legacy: Boolean get() = header.version != SandFile.V_ERASURE
}

class DecodedChunk(val index: Int, val data: ByteArray, val meta: SandFile.Metadata, val partsUsed: List<Int>, val compressed: ByteArray)

/** `internal/archive/chunked.go`: one chunk in, n sealed parts out, and back. */
object ChunkCodec {
    /** `archive.EncodeChunk`: compress, cut k-of-n, seal each shard under the chunk's HKDF key. */
    fun encodeChunk(plan: ChunkPlan, index: Int, plaintext: ByteArray, master: ByteArray): List<ByteArray> {
        val key = SandCrypto.deriveChunkKey(master, plan.archiveId, index)
        try {
            return encodeChunkKeyed(plan, index, plaintext, key, ::freshNonce)
        } finally {
            key.fill(0)
        }
    }

    private fun freshNonce(): ByteArray = SandCrypto.randomBytes(SandCrypto.NONCE_SIZE)

    /** [nonce] is injectable so the tests can pin bytes; production always passes fresh randomness. */
    fun encodeChunkKeyed(plan: ChunkPlan, index: Int, plaintext: ByteArray, key: ByteArray, nonce: () -> ByteArray): List<ByteArray> {
        require(key.size == 32) { "a chunk key is 32 bytes, got ${key.size}" }
        val want = plan.plaintextSize(index)
        require(plaintext.size == want) { "chunk $index of ${plan.chunkCount} must be $want bytes, got ${plaintext.size}" }
        plan.scheme.check()?.let { throw IllegalArgumentException(it) }
        val compressed = Zstd3.compress(plaintext)
        val shards = Erasure.encode(compressed, plan.scheme.data, plan.scheme.total)
        val meta = SandFile.Metadata(
            filename = plan.filename,
            originalHash = plan.originalHash,
            originalSize = plan.originalSize,
            compressedSize = compressed.size.toLong(),
            wasPadded = false,
            chunkCount = plan.chunkCount,
            chunkSize = plan.chunkSize,
        )
        return shards.mapIndexed { i, shard ->
            val h = SandFile.Header(
                version = SandFile.V_ERASURE,
                part = i + 1,
                archiveId = plan.archiveId,
                chunkIndex = index,
                dataShards = plan.scheme.data,
                totalShards = plan.scheme.total,
                nonce = nonce(),
            )
            SandFile.seal(h, meta, shard, key)
        }
    }

    /** `archive.OpenShard`: a chunked part, opened under its chunk key. */
    fun openShard(blob: ByteArray, master: ByteArray): OpenedShard {
        val part = SandFile.readPart(blob)
        val key = SandCrypto.deriveChunkKey(master, part.header.archiveId, part.header.chunkIndex)
        try {
            val (meta, data) = SandFile.open(part, key)
            return OpenedShard(part.header, meta, data)
        } finally {
            key.fill(0)
        }
    }

    /** `archive.AssembleChunk`: the shards must agree on archive, chunk, code and file. */
    fun assemble(shards: List<OpenedShard>): DecodedChunk {
        require(shards.isNotEmpty()) { "no parts to rebuild a chunk from" }
        val ref = shards[0]
        val byNumber = HashMap<Int, ByteArray>()
        val used = ArrayList<Int>()
        for (s in shards) {
            require(s.header.archiveId.contentEquals(ref.header.archiveId)) { "archive ID mismatch: parts belong to different archives" }
            require(s.header.chunkIndex == ref.header.chunkIndex) { "chunk index mismatch: parts belong to chunks ${ref.header.chunkIndex} and ${s.header.chunkIndex}" }
            require(s.header.version == ref.header.version && s.header.dataShards == ref.header.dataShards &&
                s.header.totalShards == ref.header.totalShards) { "shards were cut with different codes: ${ref.scheme} and ${s.scheme}" }
            require(s.meta.originalHash.contentEquals(ref.meta.originalHash)) { "original hash mismatch: parts belong to different archives" }
            require(!byNumber.containsKey(s.header.part)) { "duplicate shard number ${s.header.part}" }
            byNumber[s.header.part] = s.data
            used += s.header.part
        }
        val scheme = ref.scheme
        require(byNumber.size >= scheme.data) { "rebuilding a $scheme chunk needs ${scheme.data} shards, got ${byNumber.size}" }
        val compressed = if (ref.header.version == SandFile.V_ERASURE) {
            Erasure.reconstruct(byNumber, scheme.data, scheme.total, ref.meta.compressedSize.toInt())
        } else {
            Erasure.reconstructXor(byNumber, ref.meta.wasPadded)
        }
        val want = ref.meta.chunkPlaintextSize(ref.header.chunkIndex)
        val data = Zstd3.decompress(compressed, want.toInt())
        return DecodedChunk(ref.header.chunkIndex, data, ref.meta, used, compressed)
    }
}

/** Object names on an account (`vault.ChunkShardKey`). */
object PartKeys {
    fun chunkShard(archiveIdHex: String, chunkIndex: Int, part: Int): String =
        String.format(java.util.Locale.ROOT, "%s-c%07d-p%d.sand", archiveIdHex, chunkIndex, part)

    /** The whole-file layout's name, read only. */
    fun shard(archiveIdHex: String, part: Int): String = String.format(java.util.Locale.ROOT, "%s-p%d.sand", archiveIdHex, part)

    const val BACKUP = "manifest.sand"
}
