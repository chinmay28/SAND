package com.sandvault.app.core.vault

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayInputStream
import java.time.Instant
import java.util.zip.ZipInputStream

/**
 * The recovery kit (`kit.go`, `kitcode.go`, `kitzip.go`): a zip holding
 * `kit.sand`, an envelope sealed under Argon2id (t=8, 512 MiB) of a
 * 25-character code or the vault password, around a payload that carries the
 * snapshot, every account's full config and the lost vault's vault key.
 *
 * The phone reads kits; it does not write them yet.
 */
object RecoveryKit {
    const val MAGIC = "SAND-KIT"
    const val VERSION = 1
    const val CHECK = "SAND-KIT-OK"
    const val FILE = "kit.sand"
    const val SECRET_CODE = "code"
    const val SECRET_PASSWORD = "password"

    class NotAKit(message: String) : Exception(message)
    class Damaged(message: String) : Exception(message)
    class WrongSecret(message: String) : Exception(message)

    /** What can be read without the secret (`InspectKit`). */
    data class Envelope(val kitId: String, val createdAt: Instant?, val secret: String, internal val raw: Map<String, JsonElement>)

    /** The opened payload (`vault.Kit`). */
    class Kit internal constructor(internal val raw: Map<String, JsonElement>) {
        val kitId: String get() = raw.string("kit_id") ?: ""
        val createdAt: Instant? get() = raw.time("created_at")
        val snapshot: ManifestBackup.Snapshot get() = ManifestBackup.Snapshot(raw.obj("snapshot") ?: emptyMap())
        val accounts: List<AccountConfig> get() = raw.array("accounts")?.mapNotNull { (it as? JsonObject)?.let(AccountConfig::of) } ?: emptyList()
        val vaultKey: ByteArray? get() = raw.string("vault_key")?.let { J.unb64.decode(it) }?.takeIf { it.size == 32 }
        val defaultAccounts: List<String> get() = raw.stringList("default_accounts")
        val defaultScheme: String get() = raw.string("default_scheme") ?: ""
        val movieApiKey: String get() = raw.string("movie_api_key") ?: ""
        val backupDisabled: Boolean get() = raw.bool("manifest_backup_disabled") == true
        internal val backupDelay: JsonElement? get() = raw["manifest_backup_delay_seconds"]
    }

    /** `ReadKitZip`: a bare `kit.sand`, or the zip around one. */
    fun readZip(data: ByteArray): ByteArray {
        val start = data.indexOfFirst { it.toInt().toChar() !in " \t\r\n" }
        if (start >= 0 && data[start] == '{'.code.toByte()) return data
        ZipInputStream(ByteArrayInputStream(data)).use { zip ->
            var any = false
            while (true) {
                val e = zip.nextEntry ?: break
                any = true
                if (e.name == FILE) {
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 512L shl 20) throw Damaged("$FILE is larger than any kit")
                        out.write(buf, 0, n)
                    }
                    return out.toByteArray()
                }
            }
            if (!any) throw NotAKit("this is not a SAND recovery kit: it is neither a zip nor a $FILE")
        }
        throw NotAKit("this is not a SAND recovery kit: the archive holds no $FILE")
    }

    fun inspect(kitSand: ByteArray): Envelope {
        val m = try { J.parseObject(kitSand) } catch (e: Exception) { throw NotAKit("this is not a SAND recovery kit") }
        if (m.string("magic") != MAGIC) throw NotAKit("this is not a SAND recovery kit (magic \"${m.string("magic")}\")")
        val v = m.int("version")
        if (v != VERSION) throw NotAKit("this kit was written by a later version of SAND (kit format $v, this app understands $VERSION)")
        val secret = m.string("secret").takeIf { it == SECRET_CODE || it == SECRET_PASSWORD } ?: SECRET_CODE
        return Envelope(m.string("kit_id") ?: "", m.time("created_at"), secret, m)
    }

    /** `OpenKit`: a code is normalised and check-summed before Argon2 runs. */
    fun open(kitSand: ByteArray, secret: String): Kit {
        val env = inspect(kitSand)
        val typed = if (env.secret == SECRET_CODE) KitCode.normalize(secret) else secret
        val key = Kdf.bounded(Kdf.of(env.raw.obj("kdf"))).derive(typed)
        try {
            val check = try { Sealed.open(key, env.raw.obj("check")) } catch (e: DecryptionFailed) { null }
            if (check == null || !SandCrypto.constantTimeEquals(check, CHECK.toByteArray())) {
                throw WrongSecret(if (env.secret == SECRET_CODE) "this code does not open this kit (kit ${env.kitId.take(8)})" else "wrong password")
            }
            val payload = try {
                Sealed.openJson(key, env.raw.obj("payload")) as JsonObject
            } catch (e: Exception) {
                throw Damaged("this recovery kit is damaged: ${e.message}")
            }
            return Kit(payload)
        } finally {
            key.fill(0)
        }
    }
}

/**
 * The recovery code (`kitcode.go`): 24 Crockford base-32 symbols of 120
 * random bits and a check symbol, five bits of SHA-256 of those bits.
 */
object KitCode {
    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val SYMBOLS = 25

    class Typo(message: String) : IllegalArgumentException(message)

    /** `NormalizeKitCode`. */
    fun normalize(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw) {
            if (ch in "- \t\n\r_.") continue
            var c = ch.uppercaseChar()
            if (c == 'I' || c == 'L') c = '1'
            if (c == 'O') c = '0'
            if (ALPHABET.indexOf(c) < 0) throw Typo("\"$ch\" is not a character a recovery code uses")
            sb.append(c)
        }
        val code = sb.toString()
        if (code.length != SYMBOLS) throw Typo("a recovery code is 25 characters long — this one has ${code.length}")
        val body = decode(code.substring(0, SYMBOLS - 1))
        if (code[SYMBOLS - 1] != check(body)) throw Typo("that code has a typo in it")
        return code
    }

    fun looksValid(raw: String): Boolean = runCatching { normalize(raw) }.isSuccess

    fun check(raw: ByteArray): Char = ALPHABET[(SandCrypto.sha256(raw)[0].toInt() and 0xff) shr 3]

    /** Standard base 32, most significant bit first, over [ALPHABET], no padding. */
    fun decode(symbols: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in symbols) {
            buffer = (buffer shl 5) or ALPHABET.indexOf(c)
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        if (bits > 0 && (buffer and ((1 shl bits) - 1)) != 0) throw Typo("that code has a typo in it")
        return out.toByteArray()
    }

    fun encode(raw: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in raw) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                sb.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }

    fun format(bare: String): String = bare.chunked(5).joinToString("-")
}

internal fun JsonArray.objects(): List<JsonObject> = mapNotNull { it as? JsonObject }
