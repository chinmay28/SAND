package com.sandvault.app.core.vault

import java.nio.ByteBuffer

/**
 * One stored part (`internal/sandfile`), versions 3 and 4 — the chunked
 * layouts every vault upload has written since chunking existed. Big-endian
 * throughout. The whole cleartext header, nonce included, is the GCM
 * associated data; the 4-byte payload length after it is not.
 *
 * ```
 * v4: "SAND" 4 part(1) archiveID(16) chunk(4) k(1) n(1) nonce(12) | len(4) ciphertext+tag
 * v3: "SAND" 3 part(1) archiveID(16) chunk(4)            nonce(12) | len(4) ciphertext+tag
 * plaintext: hash(32) size(8) compressed(8) padded(1) chunks(4) chunkSize(4) nameLen(2) name | shard
 * ```
 *
 * Versions 1 and 2 (whole files, keyed by Argon2) are recognised and refused:
 * the phone app has no whole-file reader, as the server's `OpenReader` has none.
 */
object SandFile {
    val MAGIC = byteArrayOf('S'.code.toByte(), 'A'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte())
    const val V_WHOLE_LEGACY = 1
    const val V_WHOLE = 2
    const val V_CHUNKED = 3
    const val V_ERASURE = 4
    const val MAX_FILENAME = 512

    data class Header(
        val version: Int,
        val part: Int,
        val archiveId: ByteArray,
        val chunkIndex: Int,
        val dataShards: Int,
        val totalShards: Int,
        val nonce: ByteArray,
    ) {
        val scheme: Scheme get() = if (version == V_ERASURE) Scheme(dataShards, totalShards) else Scheme.LEGACY
    }

    data class Metadata(
        val filename: String,
        val originalHash: ByteArray,
        val originalSize: Long,
        val compressedSize: Long,
        val wasPadded: Boolean,
        val chunkCount: Int,
        val chunkSize: Int,
    ) {
        /** `Metadata.ChunkPlaintextSize`. */
        fun chunkPlaintextSize(index: Int): Long {
            require(index in 0 until chunkCount) { "chunk $index out of range: archive has $chunkCount" }
            if (chunkSize == 0) return originalSize
            val offset = index.toLong() * chunkSize
            val remaining = originalSize - offset
            return if (remaining < chunkSize) remaining else chunkSize.toLong()
        }
    }

    class Part(val header: Header, val aad: ByteArray, val ciphertext: ByteArray)

    class FormatError(message: String) : Exception(message)

    fun marshalHeader(h: Header): ByteArray {
        checkShardNumber(h)
        require(h.nonce.size == SandCrypto.NONCE_SIZE) { "nonce must be 12 bytes, got ${h.nonce.size}" }
        val size = when (h.version) {
            V_ERASURE -> 4 + 1 + 1 + 16 + 4 + 1 + 1 + 12
            V_CHUNKED -> 4 + 1 + 1 + 16 + 4 + 12
            else -> throw FormatError("cannot write format version ${h.version}")
        }
        val b = ByteBuffer.allocate(size)
        b.put(MAGIC).put(h.version.toByte()).put(h.part.toByte()).put(h.archiveId).putInt(h.chunkIndex)
        if (h.version == V_ERASURE) b.put(h.dataShards.toByte()).put(h.totalShards.toByte())
        b.put(h.nonce)
        return b.array()
    }

    private fun checkShardNumber(h: Header) {
        if (h.version != V_ERASURE) {
            if (h.part !in 1..3) throw FormatError("invalid part number: ${h.part}")
            return
        }
        try {
            Erasure.validateScheme(h.dataShards, h.totalShards)
        } catch (e: IllegalArgumentException) {
            throw FormatError(e.message ?: "invalid scheme")
        }
        if (h.part < 1 || h.part > h.totalShards) {
            throw FormatError("invalid shard number ${h.part} for a code of ${h.totalShards} shards")
        }
    }

    /** `MarshalChunkMetadata`. */
    fun marshalChunkMetadata(m: Metadata): ByteArray {
        val name = m.filename.toByteArray(Charsets.UTF_8)
        if (name.size > MAX_FILENAME) throw FormatError("filename too long: ${name.size} > $MAX_FILENAME")
        if (m.chunkCount == 0) throw FormatError("chunk count must be at least 1")
        if (m.chunkSize == 0) throw FormatError("chunk size must not be zero")
        val b = ByteBuffer.allocate(32 + 8 + 8 + 1 + 4 + 4 + 2 + name.size)
        b.put(m.originalHash).putLong(m.originalSize).putLong(m.compressedSize)
            .put(if (m.wasPadded) 1 else 0).putInt(m.chunkCount).putInt(m.chunkSize)
            .putShort(name.size.toShort()).put(name)
        return b.array()
    }

    /** Header, payload length and the sealed metadata + shard (`sandfile.Seal`). */
    fun seal(h: Header, m: Metadata, shard: ByteArray, key: ByteArray): ByteArray {
        val header = marshalHeader(h)
        val meta = marshalChunkMetadata(m)
        val plain = ByteArray(meta.size + shard.size)
        System.arraycopy(meta, 0, plain, 0, meta.size)
        System.arraycopy(shard, 0, plain, meta.size, shard.size)
        val ct = SandCrypto.seal(key, h.nonce, plain, header)
        plain.fill(0)
        val out = ByteBuffer.allocate(header.size + 4 + ct.size)
        out.put(header).putInt(ct.size).put(ct)
        return out.array()
    }

    /** `sandfile.ReadPart` for the chunked versions. */
    fun readPart(data: ByteArray): Part {
        if (data.size < 5) throw FormatError("data too short for a part file")
        for (i in 0 until 4) if (data[i] != MAGIC[i]) throw FormatError("invalid magic: expected SAND")
        val b = ByteBuffer.wrap(data)
        b.position(4)
        val version = b.get().toInt() and 0xff
        when (version) {
            V_ERASURE, V_CHUNKED -> {}
            V_WHOLE, V_WHOLE_LEGACY -> throw FormatError(
                "format version $version stores a whole file, which the phone app cannot read — " +
                    "convert it on a server (sand vault convert)")
            else -> throw FormatError("unsupported version: $version")
        }
        val need = if (version == V_ERASURE) 40 else 38
        if (data.size < need) throw FormatError("data too short for a version $version header")
        val part = b.get().toInt() and 0xff
        val id = ByteArray(16).also { b.get(it) }
        val chunk = b.int
        var k = 0
        var n = 0
        if (version == V_ERASURE) {
            k = b.get().toInt() and 0xff
            n = b.get().toInt() and 0xff
        }
        val nonce = ByteArray(12).also { b.get(it) }
        val h = Header(version, part, id, chunk, k, n, nonce)
        checkShardNumber(h)
        val headerLen = b.position()
        if (data.size - headerLen < 4) throw FormatError("file too short: missing payload size")
        val payloadSize = b.int.toLong() and 0xffffffffL
        if (data.size - headerLen - 4 < payloadSize) {
            throw FormatError("file truncated: expected $payloadSize payload bytes, got ${data.size - headerLen - 4}")
        }
        val ct = data.copyOfRange(headerLen + 4, headerLen + 4 + payloadSize.toInt())
        return Part(h, data.copyOfRange(0, headerLen), ct)
    }

    /** `Part.Open`: the metadata and this part's shard. */
    fun open(p: Part, key: ByteArray): Pair<Metadata, ByteArray> {
        val plain = SandCrypto.open(key, p.header.nonce, p.ciphertext, p.aad)
        return unmarshalChunkMetadata(plain)
    }

    private fun unmarshalChunkMetadata(data: ByteArray): Pair<Metadata, ByteArray> {
        try {
            val b = ByteBuffer.wrap(data)
            val hash = ByteArray(32).also { b.get(it) }
            val size = b.long
            val compressed = b.long
            val padded = b.get().toInt() == 1
            val count = b.int
            val chunkSize = b.int
            if (count == 0 || chunkSize == 0) throw FormatError("invalid chunking: $count chunks of $chunkSize bytes")
            val nameLen = b.short.toInt() and 0xffff
            if (nameLen > MAX_FILENAME) throw FormatError("filename length $nameLen exceeds max $MAX_FILENAME")
            val name = ByteArray(nameLen).also { b.get(it) }
            val rest = data.copyOfRange(b.position(), data.size)
            return Metadata(String(name, Charsets.UTF_8), hash, size, compressed, padded, count, chunkSize) to rest
        } catch (e: java.nio.BufferUnderflowException) {
            throw FormatError("reading part metadata: truncated")
        }
    }
}
