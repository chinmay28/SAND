package com.sandvault.app.core.vault

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * `vault.sand`, the vault file (`internal/vault/store.go`): JSON, its secrets
 * in AES-256-GCM sections under the vault key, which is Argon2id of the
 * password with the parameters the file names.
 *
 * Read and written as a JSON tree: the sections the phone opens (providers,
 * manifest) are re-sealed on every write; everything else — the sealed
 * settings, sub vaults, kit bookkeeping, health-check knobs — is carried
 * through exactly as it was, ciphertext included.
 */
class VaultFile(val file: File) {
    val exists: Boolean get() = file.isFile

    class WrongPassword : Exception("wrong password")
    class Unsupported(message: String) : Exception(message)

    /** The file as read, before any password. */
    class Store internal constructor(internal val raw: MutableMap<String, JsonElement>) {
        val version: Int get() = raw.int("version") ?: 0
        internal val kdf: Kdf get() = Kdf.of(raw.obj("kdf"))
        val policy: String get() = raw.string("policy")?.takeIf { it == "strict" || it == "redundant" } ?: "strict"
        val defaultAccounts: List<String> get() = raw.stringList("default_accounts")
        val defaultScheme: String get() = raw.string("default_scheme") ?: ""
        val backupDisabled: Boolean get() = raw.bool("manifest_backup_disabled") == true
        val subVaultCount: Int get() = raw.array("sub_vaults")?.size ?: 0
    }

    fun read(): Store {
        val raw = J.parseObject(file.readBytes())
        val s = Store(raw)
        if (s.version < MIN_VERSION || s.version > VERSION) {
            throw Unsupported("unsupported vault version ${s.version} (this app understands $MIN_VERSION to $VERSION)")
        }
        return s
    }

    /** `unsealStore`: derive the vault key, check it, open every section the phone needs. */
    fun unlock(password: String): OpenVault = unlockWith(read()) { it.derive(password) }

    internal fun unlockWith(store: Store, key: (Kdf) -> ByteArray): OpenVault {
        val vaultKey = key(store.kdf)
        val check = try {
            Sealed.open(vaultKey, store.raw.obj("check"))
        } catch (e: DecryptionFailed) {
            vaultKey.fill(0)
            throw WrongPassword()
        }
        if (!SandCrypto.constantTimeEquals(check, CHECK.toByteArray())) {
            vaultKey.fill(0)
            throw WrongPassword()
        }
        val dataKey = Sealed.open(vaultKey, store.raw.obj("data_key"))
        val retired = LinkedHashMap<String, ByteArray>()
        for (r in store.raw.array("retired_keys") ?: emptyList()) {
            val o = r as? JsonObject ?: continue
            retired[o.string("id") ?: ""] = Sealed.open(vaultKey, o.obj("key"))
        }
        val providers = (Sealed.openJson(vaultKey, store.raw.obj("providers")) as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.let { o -> AccountConfig(LinkedHashMap(o)) } }?.toMutableList()
            ?: mutableListOf()
        val manifest = Manifest.of(Sealed.openJson(vaultKey, store.raw.obj("manifest")))
        return OpenVault(this, store, vaultKey, dataKey, store.raw.string("data_key_id") ?: "", retired, providers, manifest)
    }

    /** `writeStore`: the whole file to a temporary beside it, synced, then renamed over it. */
    internal fun write(raw: MutableMap<String, JsonElement>) {
        raw["version"] = J.num(VERSION)
        val bytes = J.encodePretty(JsonObject(raw))
        val dir = file.absoluteFile.parentFile
        dir.mkdirs()
        val tmp = File.createTempFile(".sand-vault-", "", dir)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            tmp.setReadable(false, false); tmp.setReadable(true, true)
            tmp.setWritable(false, false); tmp.setWritable(true, true)
            if (!tmp.renameTo(file)) throw java.io.IOException("replacing the vault file failed")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        const val VERSION = 4
        const val MIN_VERSION = 2
        const val CHECK = "SAND-VAULT-OK"
        const val DATA_KEY_SIZE = 32

        /** `newStore`: a fresh vault under [password], strict placement, no accounts, an empty index. */
        fun create(file: File, password: String, policy: String = "strict"): OpenVault {
            require(password.isNotBlank()) { "password must not be empty" }
            require(!file.exists()) { "a vault already exists at ${file.path}" }
            val kdf = Kdf.fresh()
            val vaultKey = kdf.derive(password)
            val dataKey = SandCrypto.randomBytes(DATA_KEY_SIZE)
            val raw = linkedMapOf<String, JsonElement>(
                "version" to J.num(VERSION),
                "kdf" to kdf.toJson(),
                "check" to Sealed.seal(vaultKey, CHECK.toByteArray()),
                "data_key" to Sealed.seal(vaultKey, dataKey),
                "providers" to Sealed.sealJson(vaultKey, JsonArray(emptyList())),
                "manifest" to Sealed.sealJson(vaultKey, Manifest.empty().toJson()),
                "policy" to J.str(if (policy == "redundant") "redundant" else "strict"),
                "data_key_id" to J.str(UUID.randomUUID().toString()),
            )
            val vf = VaultFile(file)
            vf.write(raw)
            return vf.unlockWith(Store(raw)) { vaultKey }
        }
    }
}

/**
 * An unlocked vault's state: the keys in memory and the two sections the
 * phone edits. [persist] is `persistIndexLocked` with stamping on.
 */
class OpenVault internal constructor(
    val vaultFile: VaultFile,
    internal val store: VaultFile.Store,
    internal var vaultKey: ByteArray,
    internal var dataKey: ByteArray,
    var dataKeyId: String,
    internal val retired: MutableMap<String, ByteArray>,
    val accounts: MutableList<AccountConfig>,
    var manifest: Manifest,
) {
    val policy: String get() = store.policy
    val defaultAccounts: List<String> get() = store.defaultAccounts
    val defaultScheme: String get() = store.defaultScheme
    val backupDisabled: Boolean get() = store.backupDisabled
    val backupNeedsForce: Boolean get() = store.raw.bool("backup_needs_force") == true
    internal val kdf: Kdf get() = store.kdf

    /** The data key a file's parts are sealed under, by generation (`dataKeyForLocked`). */
    fun dataKeyFor(keyId: String): ByteArray? = when {
        keyId == dataKeyId -> dataKey.copyOf()
        retired.containsKey(keyId) -> retired.getValue(keyId).copyOf()
        else -> null
    }

    /**
     * Write the vault file. With [stamp], this machine's write is marked in
     * the index as the Go server marks its own.
     */
    fun persist(instance: String, stamp: Boolean = true, phone: Boolean = true, now: java.time.Instant = java.time.Instant.now()) {
        if (stamp) manifest.stamp(now, instance, reachableIds(instance), phone)
        val raw = store.raw
        raw["providers"] = Sealed.sealJson(vaultKey, JsonArray(accounts.map { it.json() }))
        raw["manifest"] = Sealed.sealJson(vaultKey, manifest.toJson())
        vaultFile.write(raw)
    }

    /** The accounts this machine can reach (`reachableHere`): clouds, and local folders that live here. */
    fun reachableIds(instance: String): List<String> = accounts.filter { it.reachableOn(instance) }.map { it.id }

    internal fun setClear(key: String, value: JsonElement?) {
        if (value == null) store.raw.remove(key) else store.raw[key] = value
    }

    internal fun clearBool(key: String) = store.raw.bool(key) == true

    /** The KDF salt this vault's copies on the accounts were sealed with. */
    internal val saltB64: String get() = store.raw.obj("kdf")?.string("salt") ?: ""

    fun lock() {
        vaultKey.fill(0)
        dataKey.fill(0)
        retired.values.forEach { it.fill(0) }
    }
}

/**
 * One connected account (`provider.Config`), kept as its JSON object:
 * credentials and every option the phone does not use travel through intact,
 * so an account a server connected (or a kit carried) is never changed by
 * being read here.
 */
class AccountConfig internal constructor(internal val raw: MutableMap<String, JsonElement>) {
    val id: String get() = raw.string("id") ?: ""
    val kind: String get() = raw.string("kind") ?: ""
    val name: String get() = raw.string("name") ?: ""
    val host: String get() = raw.string("host") ?: ""
    val color: String get() = raw.string("color") ?: ""
    val replicaFolder: String get() = raw.string("replica_folder") ?: ""
    val addedAt: String get() = raw.string("added_at") ?: J.ZERO_TIME
    val options: Map<String, String>
        get() = raw.obj("options")?.mapNotNull { (k, v) -> v.stringOrNull()?.let { k to it } }?.toMap() ?: emptyMap()

    fun option(key: String): String = options[key] ?: ""

    /** Backends reached through this machine rather than over the network (`Spec.Local`). */
    val local: Boolean get() = kind in LOCAL_KINDS

    /** `reachableHere`. */
    fun reachableOn(instance: String): Boolean = if (!local) true else host.isNotEmpty() && host == instance

    /** `livesElsewhere`. */
    fun livesElsewhere(instance: String): Boolean = local && host.isNotEmpty() && host != instance

    fun setOption(key: String, value: String) {
        val o = LinkedHashMap(raw.obj("options") ?: emptyMap())
        o[key] = J.str(value)
        raw["options"] = JsonObject(o)
    }

    fun setName(name: String) { raw["name"] = J.str(name) }

    /** A copy for another role: replicas live in the account's replica folder (`Config.AtRole`). */
    fun atReplicaFolder(): AccountConfig? {
        val folder = replicaFolder.trim().takeIf { it.isNotEmpty() } ?: return null
        val key = FOLDER_KEYS[kind] ?: return null
        val copy = AccountConfig(LinkedHashMap(raw))
        copy.setOption(key, folder)
        val o = LinkedHashMap(copy.raw.obj("options") ?: emptyMap())
        o.remove("folder_id")
        copy.raw["options"] = JsonObject(o)
        return copy
    }

    internal fun json(): JsonObject = JsonObject(raw)

    companion object {
        val LOCAL_KINDS = setOf("local", "icloud", "proton", "mega", "jottacloud", "synccom", "tresorit", "icedrive")

        /** Which option names a backend's folder, for the replica role. */
        private val FOLDER_KEYS = mapOf(
            "local" to "path", "webdav" to "prefix", "s3" to "prefix", "dropbox" to "prefix", "gdrive" to "folder",
        )

        fun create(kind: String, name: String, options: Map<String, String>, host: String): AccountConfig {
            val m = linkedMapOf<String, JsonElement>(
                "id" to J.str(UUID.randomUUID().toString()),
                "kind" to J.str(kind),
                "name" to J.str(name),
                "options" to JsonObject(options.mapValues { J.str(it.value) }),
                "added_at" to J.time(java.time.Instant.now()),
            )
            if (host.isNotEmpty()) m["host"] = J.str(host)
            return AccountConfig(m)
        }

        fun of(e: JsonElement): AccountConfig = AccountConfig(LinkedHashMap(e as JsonObject))
    }
}
