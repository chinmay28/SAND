package com.sandvault.app.core.vault

/**
 * The erasure code, ported line for line from `internal/splitter`: a
 * systematic Cauchy Reed-Solomon code over GF(2⁸) with the primitive
 * polynomial 0x11d. Parity row p (counted from 0, p >= k) has coefficient
 * 1/(p ⊕ j) for data column j. Any k of the n shards rebuild the data.
 *
 * This is SAND's own code, not klauspost/reedsolomon's matrix: shards written
 * by one must be read by the other, which `ErasureVectorsTest` checks byte for
 * byte against shards the Go code cut.
 */
object Erasure {
    const val MAX_SHARDS = 255
    private const val PRIMITIVE_POLY = 0x11d

    private val exp = IntArray(512)
    private val log = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x
            log[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor PRIMITIVE_POLY
        }
        for (i in 255 until 512) exp[i] = exp[i - 255]
    }

    fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

    fun div(a: Int, b: Int): Int {
        require(b != 0) { "division by zero in GF(256)" }
        if (a == 0) return 0
        return exp[log[a] - log[b] + 255]
    }

    fun inv(a: Int): Int = div(1, a)

    private fun addInto(dst: ByteArray, src: ByteArray, c: Int) {
        when (c) {
            0 -> return
            1 -> for (i in dst.indices) dst[i] = (dst[i].toInt() xor src[i].toInt()).toByte()
            else -> {
                val logC = log[c]
                for (i in src.indices) {
                    val v = src[i].toInt() and 0xff
                    if (v != 0) dst[i] = (dst[i].toInt() xor exp[logC + log[v]]).toByte()
                }
            }
        }
    }

    fun validateScheme(data: Int, total: Int) {
        require(data >= 1) { "a code needs at least one data shard, got $data" }
        require(total >= data) { "a code cannot have fewer shards ($total) than data shards ($data)" }
        require(total <= MAX_SHARDS) { "a code cannot have more than $MAX_SHARDS shards, got $total" }
    }

    /** Row i of the n×k encoding matrix: identity for data rows, Cauchy below. */
    fun matrix(data: Int, total: Int): Array<IntArray> = Array(total) { p ->
        IntArray(data) { j ->
            if (p < data) (if (p == j) 1 else 0) else inv(p xor j)
        }
    }

    /** `splitter.Encode`: k consecutive slices of the zero-padded input, then n−k parity shards. */
    fun encode(input: ByteArray, dataShards: Int, totalShards: Int): List<ByteArray> {
        validateScheme(dataShards, totalShards)
        var shardLen = (input.size + dataShards - 1) / dataShards
        if (shardLen == 0) shardLen = 1
        val out = ArrayList<ByteArray>(totalShards)
        for (j in 0 until dataShards) {
            val s = ByteArray(shardLen)
            val from = j * shardLen
            if (from < input.size) System.arraycopy(input, from, s, 0, minOf(shardLen, input.size - from))
            out.add(s)
        }
        val m = matrix(dataShards, totalShards)
        for (p in dataShards until totalShards) {
            val shard = ByteArray(shardLen)
            for (j in 0 until dataShards) addInto(shard, out[j], m[p][j])
            out.add(shard)
        }
        return out
    }

    /**
     * `splitter.Reconstruct`: shards by number (1..n); the first k present, in
     * shard order, are used, and the rebuilt bytes are cut to [size].
     */
    fun reconstruct(shards: Map<Int, ByteArray>, dataShards: Int, totalShards: Int, size: Int): ByteArray {
        validateScheme(dataShards, totalShards)
        val have = ArrayList<Int>(dataShards)
        var shardLen = -1
        var index = 1
        while (index <= totalShards && have.size < dataShards) {
            val s = shards[index]
            if (s != null) {
                if (shardLen < 0) shardLen = s.size
                else if (s.size != shardLen) {
                    throw IllegalArgumentException(
                        "shard $index is ${s.size} bytes, expected $shardLen — the shards do not belong together")
                }
                have.add(index)
            }
            index++
        }
        if (have.size < dataShards) {
            throw IllegalArgumentException("rebuilding needs $dataShards of the $totalShards shards, got ${have.size}")
        }
        if (size > shardLen * dataShards) {
            throw IllegalArgumentException("$dataShards shards of $shardLen bytes cannot hold $size bytes")
        }
        val rebuilt = ByteArray(shardLen * dataShards)
        val systematic = have.withIndex().all { (i, n) -> n == i + 1 }
        if (systematic) {
            for ((i, n) in have.withIndex()) System.arraycopy(shards.getValue(n), 0, rebuilt, i * shardLen, shardLen)
            return rebuilt.copyOf(size)
        }
        val m = matrix(dataShards, totalShards)
        val square = Array(dataShards) { i -> m[have[i] - 1] }
        val inverse = invert(square)
        for (j in 0 until dataShards) {
            val piece = ByteArray(shardLen)
            for ((i, n) in have.withIndex()) addInto(piece, shards.getValue(n), inverse[j][i])
            System.arraycopy(piece, 0, rebuilt, j * shardLen, shardLen)
        }
        return rebuilt.copyOf(size)
    }

    /** Gauss-Jordan over GF(2⁸), the same pivoting as `splitter.invert`. */
    fun invert(m: Array<IntArray>): Array<IntArray> {
        val n = m.size
        val work = Array(n) { m[it].copyOf() }
        val inv = Array(n) { i -> IntArray(n).also { it[i] = 1 } }
        for (row in work) require(row.size == n) { "cannot invert a matrix that is not square" }
        for (col in 0 until n) {
            var pivot = -1
            for (row in col until n) if (work[row][col] != 0) { pivot = row; break }
            if (pivot < 0) throw IllegalArgumentException("the shards given do not form an invertible set")
            run { val t = work[col]; work[col] = work[pivot]; work[pivot] = t }
            run { val t = inv[col]; inv[col] = inv[pivot]; inv[pivot] = t }
            val scale = work[col][col]
            if (scale != 1) {
                val f = inv(scale)
                for (j in 0 until n) {
                    work[col][j] = mul(work[col][j], f)
                    inv[col][j] = mul(inv[col][j], f)
                }
            }
            for (row in 0 until n) {
                if (row == col || work[row][col] == 0) continue
                val f = work[row][col]
                for (j in 0 until n) {
                    work[row][j] = work[row][j] xor mul(work[col][j], f)
                    inv[row][j] = inv[row][j] xor mul(inv[col][j], f)
                }
            }
        }
        return inv
    }

    // ---- formats 1 to 3: two halves and their XOR (read only) ----

    /** `splitter.ReconstructXOR`. */
    fun reconstructXor(parts: Map<Int, ByteArray>, wasPadded: Boolean): ByteArray {
        val p1 = parts[1]
        val p2 = parts[2]
        val p3 = parts[3]
        val (first, second) = when {
            p1 != null && p2 != null -> p1 to p2
            p1 != null && p3 != null -> p1 to xor(p1, p3)
            p2 != null && p3 != null -> xor(p2, p3) to p2
            else -> throw IllegalArgumentException("reconstruct requires at least 2 of 3 parts")
        }
        require(first.size == second.size) { "parts have mismatched lengths (${first.size} vs ${second.size})" }
        val out = first + second
        return if (wasPadded && out.isNotEmpty()) out.copyOf(out.size - 1) else out
    }

    /** `splitter.Split` then the XOR parity, for remaking a legacy shard. */
    fun splitXor(data: ByteArray): List<ByteArray> {
        val d = if (data.size % 2 != 0) data.copyOf(data.size + 1) else data
        val mid = d.size / 2
        val a = d.copyOfRange(0, mid)
        val b = d.copyOfRange(mid, d.size)
        return listOf(a, b, xor(a, b))
    }

    private fun xor(a: ByteArray, b: ByteArray): ByteArray {
        require(a.size == b.size) { "XOR: slices must be equal length (got ${a.size} and ${b.size})" }
        return ByteArray(a.size) { (a[it].toInt() xor b[it].toInt()).toByte() }
    }
}
