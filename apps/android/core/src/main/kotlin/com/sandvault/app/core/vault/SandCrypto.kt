package com.sandvault.app.core.vault

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The primitives SAND Vault is built from, exactly as `internal/crypto` uses
 * them: Argon2id for passwords, HKDF-SHA256 for keys derived from the random
 * data key, AES-256-GCM with a 12-byte random nonce and a 16-byte tag.
 *
 * Nothing here is new crypto. Every function is the Go one's counterpart and
 * is held to it by the cross-implementation vectors in `src/test/resources/vectors`.
 */
object SandCrypto {
    const val KEY_SIZE = 32
    const val NONCE_SIZE = 12
    const val TAG_BITS = 128

    private val random = SecureRandom()

    /** The vault's, a sub vault's and standalone mode's parameters (`DefaultArgon2Params`). */
    val VAULT_KDF = Argon2Params(time = 3, memoryKiB = 64 * 1024, threads = 4)

    /** A recovery kit's and a snapshot's (`KitArgon2Params`). */
    val KIT_KDF = Argon2Params(time = 8, memoryKiB = 512 * 1024, threads = 4)

    data class Argon2Params(val time: Int, val memoryKiB: Int, val threads: Int)

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    /**
     * Argon2id, version 0x13, 32 bytes out: `argon2.IDKey([]byte(password), salt, t, m, p, 32)`.
     * The password is its UTF-8 bytes, as a Go string is.
     */
    fun argon2id(password: String, salt: ByteArray, params: Argon2Params, keyLen: Int = KEY_SIZE): ByteArray {
        val p = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(params.time)
            .withMemoryAsKB(params.memoryKiB)
            .withParallelism(params.threads)
            .withSalt(salt)
            .build()
        val gen = Argon2BytesGenerator()
        gen.init(p)
        val out = ByteArray(keyLen)
        val pw = password.toByteArray(Charsets.UTF_8)
        try {
            gen.generateBytes(pw, out)
        } finally {
            pw.fill(0)
        }
        return out
    }

    /** AES-256-GCM seal: ciphertext with the tag appended, as `gcm.Seal(nil, nonce, plaintext, aad)`. */
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray? = null): ByteArray {
        require(key.size == KEY_SIZE) { "key must be 32 bytes for AES-256" }
        require(nonce.size == NONCE_SIZE) { "nonce must be $NONCE_SIZE bytes" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad != null && aad.isNotEmpty()) c.updateAAD(aad)
        return c.doFinal(plaintext)
    }

    /** AES-256-GCM open; throws [DecryptionFailed] on a wrong key or damaged data. */
    fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray? = null): ByteArray {
        require(key.size == KEY_SIZE) { "key must be 32 bytes for AES-256" }
        require(nonce.size == NONCE_SIZE) { "nonce must be $NONCE_SIZE bytes" }
        if (ciphertext.size < TAG_BITS / 8) throw DecryptionFailed()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad != null && aad.isNotEmpty()) c.updateAAD(aad)
        return try {
            c.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw DecryptionFailed()
        }
    }

    /** HKDF-SHA256 (RFC 5869), extract then expand, as Go's `crypto/hkdf.Key`. */
    fun hkdfSha256(secret: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(secret)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var done = 0
        var counter = 1
        while (done < length) {
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val n = minOf(previous.size, length - done)
            System.arraycopy(previous, 0, out, done, n)
            done += n
            counter++
        }
        prk.fill(0)
        return out
    }

    private const val CHUNK_KEY_LABEL = "sand-chunk-key-v3"
    private const val PURPOSE_KEY_LABEL = "sand-purpose-key-v1"

    /**
     * `crypto.DeriveChunkKey`: HKDF-SHA256(secret = data key, salt = archive ID,
     * info = "sand-chunk-key-v3" ‖ big-endian u32 chunk index).
     */
    fun deriveChunkKey(master: ByteArray, archiveId: ByteArray, chunkIndex: Int): ByteArray {
        require(master.size == KEY_SIZE) { "master key must be 32 bytes, got ${master.size}" }
        require(archiveId.size == 16) { "an archive ID is 16 bytes" }
        val label = CHUNK_KEY_LABEL.toByteArray(Charsets.US_ASCII)
        val info = ByteArray(label.size + 4)
        System.arraycopy(label, 0, info, 0, label.size)
        info[label.size] = (chunkIndex ushr 24).toByte()
        info[label.size + 1] = (chunkIndex ushr 16).toByte()
        info[label.size + 2] = (chunkIndex ushr 8).toByte()
        info[label.size + 3] = chunkIndex.toByte()
        return hkdfSha256(master, archiveId, info, KEY_SIZE)
    }

    /** `crypto.DerivePurposeKey`. */
    fun derivePurposeKey(master: ByteArray, purpose: String): ByteArray {
        require(master.size == KEY_SIZE) { "master key must be 32 bytes, got ${master.size}" }
        require(purpose.isNotEmpty()) { "a derived key needs a purpose" }
        return hkdfSha256(master, PURPOSE_KEY_LABEL.toByteArray(), purpose.toByteArray(), KEY_SIZE)
    }

    /** `subtle.ConstantTimeCompare(a, b) == 1`. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun zero(b: ByteArray?) {
        b?.fill(0)
    }
}

/** A GCM tag that did not verify: the wrong key, or the bytes were changed. */
class DecryptionFailed : Exception("decryption failed (wrong password or corrupted data)")

internal fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val sb = StringBuilder(size * 2)
    for (b in this) {
        sb.append(digits[(b.toInt() shr 4) and 0xf]).append(digits[b.toInt() and 0xf])
    }
    return sb.toString()
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "odd-length hex" }
    return ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }
}
