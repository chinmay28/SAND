package com.sandvault.app.core.vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * The vault's JSON, read and written as a tree rather than as classes.
 *
 * That is the compatibility rule this whole package rests on: the Go server
 * writes many fields the phone app has no use for (film details, automations,
 * replication, the machine register, sub-vault inventories…), and a phone
 * that parsed into classes and wrote the classes back would silently drop
 * them. Every object here is kept whole, and only the fields the phone
 * changes are changed. Numbers keep their literal text, so a uint64 or a
 * float survives the round trip byte for byte.
 */
internal object J {
    val codec = Json { prettyPrint = false }
    val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    fun parse(text: String): JsonElement = codec.parseToJsonElement(text)

    fun parseObject(bytes: ByteArray): MutableMap<String, JsonElement> =
        LinkedHashMap(parse(String(bytes, Charsets.UTF_8)).jsonObject)

    fun encode(e: JsonElement): ByteArray = codec.encodeToString(JsonElement.serializer(), e).toByteArray(Charsets.UTF_8)

    fun encodePretty(e: JsonElement): ByteArray = pretty.encodeToString(JsonElement.serializer(), e).toByteArray(Charsets.UTF_8)

    fun obj(map: Map<String, JsonElement>) = JsonObject(map)

    fun str(s: String) = JsonPrimitive(s)
    fun num(n: Long) = JsonPrimitive(n)
    fun num(n: Int) = JsonPrimitive(n)
    fun bool(b: Boolean) = JsonPrimitive(b)
    fun arr(items: List<JsonElement>) = JsonArray(items)
    fun strings(items: List<String>) = JsonArray(items.map { JsonPrimitive(it) })

    val b64: Base64.Encoder = Base64.getEncoder()
    val unb64: Base64.Decoder = Base64.getDecoder()

    /** Go's `time.Time` marshals as RFC 3339 with nanoseconds; the zero time is year 1. */
    const val ZERO_TIME = "0001-01-01T00:00:00Z"

    fun time(t: Instant): JsonPrimitive = JsonPrimitive(DateTimeFormatter.ISO_INSTANT.format(t.atOffset(ZoneOffset.UTC)))

    fun parseTime(s: String?): Instant? {
        if (s.isNullOrBlank()) return null
        return runCatching { OffsetDateTime.parse(s, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant() }.getOrNull()
    }

    fun isZeroTime(i: Instant?): Boolean = i == null || i.epochSecond <= -62135596800L
}

internal fun Map<String, JsonElement>.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun Map<String, JsonElement>.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.let { it.longOrNull ?: it.contentOrNull?.toDoubleOrNull()?.toLong() }

internal fun Map<String, JsonElement>.int(key: String): Int? = long(key)?.toInt()

internal fun Map<String, JsonElement>.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun Map<String, JsonElement>.obj(key: String): Map<String, JsonElement>? = (this[key] as? JsonObject)

internal fun Map<String, JsonElement>.array(key: String): List<JsonElement>? = (this[key] as? JsonArray)

internal fun Map<String, JsonElement>.stringList(key: String): List<String> =
    array(key)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()

internal fun Map<String, JsonElement>.time(key: String): Instant? = J.parseTime(string(key))

internal fun JsonElement.asMap(): MutableMap<String, JsonElement> = LinkedHashMap(jsonObject)

internal fun JsonElement?.isNullish(): Boolean = this == null || this is JsonNull

/** A sealed section: `{"nonce": base64, "ciphertext": base64}`, AES-256-GCM, no associated data. */
internal object Sealed {
    fun seal(key: ByteArray, plaintext: ByteArray): JsonObject {
        val nonce = SandCrypto.randomBytes(SandCrypto.NONCE_SIZE)
        val ct = SandCrypto.seal(key, nonce, plaintext)
        return JsonObject(linkedMapOf("nonce" to J.str(J.b64.encodeToString(nonce)), "ciphertext" to J.str(J.b64.encodeToString(ct))))
    }

    fun sealJson(key: ByteArray, e: JsonElement): JsonObject = seal(key, J.encode(e))

    fun open(key: ByteArray, s: Map<String, JsonElement>?): ByteArray {
        if (s == null) throw DecryptionFailed()
        val nonce = J.unb64.decode(s.string("nonce") ?: "")
        val ct = J.unb64.decode(s.string("ciphertext") ?: "")
        if (nonce.size != SandCrypto.NONCE_SIZE) throw DecryptionFailed()
        return SandCrypto.open(key, nonce, ct)
    }

    fun openJson(key: ByteArray, s: Map<String, JsonElement>?): JsonElement = J.parse(String(open(key, s), Charsets.UTF_8))
}

/** The KDF record every envelope carries: `{"salt", "time", "memory", "threads"}`. */
internal data class Kdf(val salt: ByteArray, val time: Int, val memory: Int, val threads: Int) {
    val params get() = SandCrypto.Argon2Params(time, memory, threads)

    fun derive(password: String): ByteArray = SandCrypto.argon2id(password, salt, params)

    fun toJson(): JsonObject = JsonObject(linkedMapOf(
        "salt" to J.str(J.b64.encodeToString(salt)),
        "time" to J.num(time), "memory" to J.num(memory), "threads" to J.num(threads),
    ))

    companion object {
        fun fresh(p: SandCrypto.Argon2Params = SandCrypto.VAULT_KDF) =
            Kdf(SandCrypto.randomBytes(16), p.time, p.memoryKiB, p.threads)

        fun of(m: Map<String, JsonElement>?): Kdf {
            requireNotNull(m) { "no KDF parameters" }
            val salt = J.unb64.decode(m.string("salt") ?: throw IllegalArgumentException("no salt"))
            return Kdf(salt, m.int("time") ?: 0, m.int("memory") ?: 0, m.int("threads") ?: 0)
        }

        /**
         * Parameters read from a file somebody else held are bounded before
         * they are paid (the snapshot reader's limits): 2 GiB, 64 passes.
         */
        fun bounded(k: Kdf): Kdf {
            require(k.time in 1..64) { "these key-derivation costs are out of range (${k.time} passes)" }
            require(k.memory in 8..(2 * 1024 * 1024)) { "these key-derivation costs are out of range (${k.memory} KiB)" }
            require(k.threads in 1..255) { "these key-derivation costs are out of range (${k.threads} threads)" }
            return k
        }
    }
}

internal fun JsonElement.primitiveOrNull(): JsonPrimitive? = this as? JsonPrimitive
internal fun JsonElement.objectOrNull(): JsonObject? = this as? JsonObject
internal fun JsonElement.arrayOrNull(): JsonArray? = runCatching { jsonArray }.getOrNull()
internal fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonPrimitive.text(): String = jsonPrimitive.content
