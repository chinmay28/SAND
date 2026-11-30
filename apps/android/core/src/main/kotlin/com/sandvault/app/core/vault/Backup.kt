package com.sandvault.app.core.vault

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant

/**
 * `manifest.sand`, the copy of the index every account carries
 * (`internal/vault/backup.go`):
 *
 * ```
 * {"magic":"SAND-MANIFEST","version":1,"kdf":{…},"check":seal("SAND-MANIFEST-OK"),"payload":seal(Snapshot)}
 * ```
 *
 * sealed under the vault key, with the vault's own KDF record so a password
 * alone opens it. The snapshot carries the data keys, the index and the
 * account list — never credentials.
 */
object ManifestBackup {
    const val MAGIC = "SAND-MANIFEST"
    const val VERSION = 1
    const val CHECK = "SAND-MANIFEST-OK"

    /** The payload: `vault.Snapshot`. */
    class Snapshot internal constructor(internal val raw: Map<String, JsonElement>) {
        val createdAt: Instant? get() = raw.time("created_at")
        val policy: String get() = raw.string("policy") ?: "strict"
        val keyId: String get() = raw.string("key_id") ?: ""
        val dataKey: ByteArray get() = J.unb64.decode(raw.string("data_key") ?: "")
        val manifest: Manifest get() = Manifest.of(raw["manifest"] ?: Manifest.empty().toJson())
        val subVaults: JsonArray get() = (raw["sub_vaults"] as? JsonArray) ?: JsonArray(emptyList())
        val accounts: List<Map<String, JsonElement>> get() = raw.array("accounts")?.mapNotNull { it as? JsonObject } ?: emptyList()

        /** Every generation the snapshot carries other than the current one. */
        val retiredKeys: Map<String, ByteArray> get() {
            val out = LinkedHashMap<String, ByteArray>()
            for (k in raw.array("keys") ?: emptyList()) {
                val o = k as? JsonObject ?: continue
                val id = o.string("id") ?: continue
                if (id == keyId) continue
                out[id] = J.unb64.decode(o.string("key") ?: "")
            }
            return out
        }
    }

    /** `snapshotLocked`. */
    fun snapshot(v: OpenVault, now: Instant = Instant.now()): JsonObject {
        val accounts = v.accounts.map { a ->
            val m = linkedMapOf<String, JsonElement>(
                "id" to J.str(a.id), "kind" to J.str(a.kind), "name" to J.str(a.name),
                "added_at" to (a.raw["added_at"] ?: J.str(J.ZERO_TIME)),
            )
            if (a.host.isNotEmpty()) m["host"] = J.str(a.host)
            JsonObject(m)
        }
        val keys = (listOf(v.dataKeyId to v.dataKey) + v.retired.map { it.key to it.value })
            .sortedBy { it.first }
            .map { (id, key) -> JsonObject(linkedMapOf("id" to J.str(id), "key" to J.str(J.b64.encodeToString(key)))) }
        val m = linkedMapOf<String, JsonElement>(
            "version" to J.num(VERSION),
            "created_at" to J.time(now),
            "policy" to J.str(v.policy),
            "data_key" to J.str(J.b64.encodeToString(v.dataKey)),
            "accounts" to JsonArray(accounts),
            "manifest" to v.manifest.toJson(),
        )
        if (v.dataKeyId.isNotEmpty()) m["key_id"] = J.str(v.dataKeyId)
        m["keys"] = JsonArray(keys)
        val subs = v.store.raw["sub_vaults"] as? JsonArray
        if (subs != null && subs.isNotEmpty()) m["sub_vaults"] = subs
        return JsonObject(m)
    }

    /** `sealBackup`. */
    fun seal(snapshot: JsonObject, kdf: Map<String, JsonElement>, vaultKey: ByteArray): ByteArray =
        J.encodePretty(JsonObject(linkedMapOf(
            "magic" to J.str(MAGIC),
            "version" to J.num(VERSION),
            "kdf" to JsonObject(kdf),
            "check" to Sealed.seal(vaultKey, CHECK.toByteArray()),
            "payload" to Sealed.sealJson(vaultKey, snapshot),
        )))

    fun sealFor(v: OpenVault, now: Instant = Instant.now()): ByteArray =
        seal(snapshot(v, now), v.store.raw.obj("kdf") ?: v.kdf.toJson(), v.vaultKey)

    class NotABackup(message: String) : Exception(message)

    private fun envelope(data: ByteArray): Map<String, JsonElement> {
        val m = try {
            J.parseObject(data)
        } catch (e: Exception) {
            throw NotABackup("this does not look like a manifest backup")
        }
        if (m.string("magic") != MAGIC) throw NotABackup("this does not look like a manifest backup (magic \"${m.string("magic")}\")")
        if (m.int("version") != VERSION) throw NotABackup("unsupported manifest backup version ${m.int("version")} (this app understands $VERSION)")
        return m
    }

    /** `Backup.opensWith`: does this vault key open the envelope's check? */
    fun opensWith(data: ByteArray, vaultKey: ByteArray): Boolean = try {
        val env = envelope(data)
        SandCrypto.constantTimeEquals(Sealed.open(vaultKey, env.obj("check")), CHECK.toByteArray())
    } catch (e: Exception) {
        false
    }

    /** Is this a manifest backup at all (whoever it belongs to)? */
    fun isBackup(data: ByteArray): Boolean = runCatching { envelope(data) }.isSuccess

    /** `openBackupWithKey`. */
    fun openWithKey(data: ByteArray, vaultKey: ByteArray): Snapshot {
        val env = envelope(data)
        val check = try { Sealed.open(vaultKey, env.obj("check")) } catch (e: DecryptionFailed) { throw VaultFile.WrongPassword() }
        if (!SandCrypto.constantTimeEquals(check, CHECK.toByteArray())) throw VaultFile.WrongPassword()
        return Snapshot(Sealed.openJson(vaultKey, env.obj("payload")) as JsonObject)
    }

    /** `OpenBackup`: with the password, under the envelope's own (bounded) KDF. */
    fun openWithPassword(data: ByteArray, password: String): Snapshot {
        val env = envelope(data)
        val key = Kdf.bounded(Kdf.of(env.obj("kdf"))).derive(password)
        try {
            return openWithKey(data, key)
        } finally {
            key.fill(0)
        }
    }
}
