package com.sandvault.app.core.vault

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The building blocks against values the Go code produced (vectors/go/primitives.json,
 * written by internal/vault/androidvectors_test.go): same inputs, same bytes out.
 */
class PrimitiveVectorsTest {
    private val doc = Vectors.json("primitives.json")

    @Test
    fun argon2idMatchesGo() {
        val cases = doc.array("argon2")!!
        assertTrue(cases.size >= 3)
        for (c in cases) {
            val m = c.jsonObject
            val key = SandCrypto.argon2id(
                m.string("password")!!, J.unb64.decode(m.string("salt")!!),
                SandCrypto.Argon2Params(m.int("time")!!, m.int("memory")!!, m.int("threads")!!),
            )
            assertEquals(m.string("password"), m.string("key"), key.toHex())
        }
    }

    @Test
    fun chunkAndPurposeKeysMatchGo() {
        for (c in doc.array("chunk_keys")!!) {
            val m = c.jsonObject
            val chunk = m["chunk"]!!.jsonPrimitive.content.toLong().toInt()
            val key = SandCrypto.deriveChunkKey(m.string("master")!!.hexToBytes(), m.string("archive")!!.hexToBytes(), chunk)
            assertEquals(m.string("key"), key.toHex())
        }
        for (c in doc.array("purpose_keys")!!) {
            val m = c.jsonObject
            assertEquals(m.string("key"), SandCrypto.derivePurposeKey(m.string("master")!!.hexToBytes(), m.string("purpose")!!).toHex())
        }
    }

    @Test
    fun aesGcmMatchesGoBothWays() {
        for (c in doc.array("gcm")!!) {
            val m = c.jsonObject
            val key = m.string("key")!!.hexToBytes()
            val nonce = m.string("nonce")!!.hexToBytes()
            val aad = m.string("aad")!!.hexToBytes()
            val pt = m.string("plaintext")!!.hexToBytes()
            val ct = m.string("ciphertext")!!.hexToBytes()
            assertArrayEquals(ct, SandCrypto.seal(key, nonce, pt, aad))
            assertArrayEquals(pt, SandCrypto.open(key, nonce, ct, aad))
            val bent = ct.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
            try {
                SandCrypto.open(key, nonce, bent, aad)
                fail("a changed tag opened")
            } catch (e: DecryptionFailed) {
            }
        }
    }

    @Test
    fun erasureShardsAreTheGoShardsAndAnyKRebuild() {
        for (c in doc.array("erasure")!!) {
            val m = c.jsonObject
            val k = m.int("data")!!
            val n = m.int("total")!!
            val input = m.string("input")!!.hexToBytes()
            val want = m.array("shards")!!.map { it.jsonPrimitive.content.hexToBytes() }
            val got = Erasure.encode(input, k, n)
            assertEquals(n, got.size)
            for (i in 0 until n) assertArrayEquals("$k-of-$n shard ${i + 1}", want[i], got[i])
            for (subset in subsets(n, k)) {
                val shards = subset.associate { it to want[it - 1] }
                assertArrayEquals("$k-of-$n from $subset", input, Erasure.reconstruct(shards, k, n, input.size))
            }
        }
    }

    /** Every k-subset where there are few, else the edges and a seeded sample (as erasure_test.go does). */
    private fun subsets(n: Int, k: Int): List<List<Int>> {
        val all = ArrayList<List<Int>>()
        fun rec(start: Int, acc: List<Int>) {
            if (all.size > 400) return
            if (acc.size == k) { all += acc; return }
            for (i in start..n) rec(i + 1, acc + i)
        }
        rec(1, emptyList())
        if (all.size <= 400) return all
        val r = java.util.Random(7)
        val out = mutableListOf((1..k).toList(), ((n - k + 1)..n).toList())
        repeat(64) { out += (1..n).shuffled(r).take(k).sorted() }
        return out
    }

    @Test
    fun zstdReadsGoFramesAndGoesBothWays() {
        for (c in doc.array("zstd")!!) {
            val m = c.jsonObject
            val plain = m.string("plain")!!.hexToBytes()
            val frame = m.string("frame")!!.hexToBytes()
            assertArrayEquals(plain, Zstd3.decompress(frame, plain.size))
            assertArrayEquals(plain, Zstd3.decompress(Zstd3.compress(plain), plain.size))
        }
    }

    @Test
    fun recoveryCodesNormaliseAsGoDoes() {
        for (c in doc.array("kit_codes")!!) {
            val m = c.jsonObject
            assertEquals(m.string("normalized"), KitCode.normalize(m.string("typed")!!))
        }
        for (bad in doc.stringList("bad_kit_codes")) {
            try {
                KitCode.normalize(bad)
                fail("$bad should be refused before the KDF runs")
            } catch (e: KitCode.Typo) {
            }
        }
    }

    @Test
    fun chunkSealOpenRoundTripAndRefusesRelabelling() {
        val master = SandCrypto.randomBytes(32)
        val id = VaultEngine.uuidBytes()
        val plain = "chunk me".repeat(1200).toByteArray()
        val plan = ChunkPlan.of(id, "a.txt", SandCrypto.sha256(plain), plain.size.toLong(), 4096, Scheme(4, 6))
        val parts = (0 until plan.chunkCount).map { ChunkCodec.encodeChunk(plan, it, plain.copyOfRange(it * 4096, minOf(plain.size, (it + 1) * 4096)), master) }
        val rebuilt = parts.mapIndexed { i, p ->
            ChunkCodec.assemble(listOf(6, 2, 5, 3).map { ChunkCodec.openShard(p[it - 1], master) }).data.also { assertEquals(plan.plaintextSize(i), it.size) }
        }.reduce { a, b -> a + b }
        assertArrayEquals(plain, rebuilt)
        // A shard renumbered in its header fails its tag: the header is the associated data.
        val bent = parts[0][0].copyOf().also { it[5] = 2 }
        try {
            ChunkCodec.openShard(bent, master)
            fail("a relabelled shard opened")
        } catch (e: DecryptionFailed) {
        }
    }
}
