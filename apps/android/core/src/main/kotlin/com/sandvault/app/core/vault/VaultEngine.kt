package com.sandvault.app.core.vault

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * SAND Vault on the phone: the vault file, the accounts and the pipeline,
 * doing what `internal/vault` does for the day-to-day operations — create,
 * unlock, list, upload, download, delete, folders, accounts, the index
 * backup on every account, and taking a newer index another machine wrote.
 *
 * Not ported (and so never attempted here): merging two indexes that both
 * changed, sub vaults, replicas, snapshots, re-encryption, maintenance scans.
 * The vault file stays readable by the Go server throughout, because
 * everything the phone does not change is written back as it was read.
 *
 * Methods block; call them off the main thread.
 */
class VaultEngine(
    val file: File,
    /** The name this machine writes the index under (`SAND_INSTANCE`). */
    val instance: String,
    private val stores: Stores = Stores(),
    /** Plaintext bytes per chunk for new uploads. */
    private val chunkSize: Int = ChunkPlan.DEFAULT_CHUNK_SIZE,
    /**
     * How long a change waits before the index goes out to the accounts, so
     * a burst of changes is one push (`DefaultBackupDelay`); 0 pushes at once,
     * on the calling thread.
     */
    private val backupDelayMs: Long = 5_000,
) {
    private var open: OpenVault? = null
    private val pool: ExecutorService = Executors.newFixedThreadPool(8) { r -> Thread(r, "sand-io").apply { isDaemon = true } }
    private val lock = Any()

    class Locked : IllegalStateException("the vault is locked")

    val exists: Boolean get() = file.isFile
    val unlocked: Boolean get() = open != null

    private fun v(): OpenVault = open ?: throw Locked()

    // ------------------------------------------------------------ open and shut

    fun create(password: String) {
        synchronized(lock) {
            val o = VaultFile.create(file, password)
            open = o
            o.persist(instance)
        }
    }

    /** Throws [VaultFile.WrongPassword]. */
    fun unlock(password: String) {
        val o = VaultFile(file).unlock(password)
        synchronized(lock) { open?.lock(); open = o }
        // Anything that changed while an account was unreachable, or while the
        // vault was locked with a push waiting, goes out now.
        requestBackup()
    }

    /** A push waiting when the vault locks is dropped; the next unlock sends one. */
    fun lock() {
        synchronized(backupGate) { pending?.cancel(false); pending = null }
        synchronized(lock) { open?.lock(); open = null }
    }

    // ------------------------------------------------------------ reading the index

    data class Listing(val dir: String, val folders: List<String>, val files: List<Entry>)

    fun list(dir: String): Listing = synchronized(lock) {
        val d = Paths.cleanDir(dir)
        val (folders, files) = v().manifest.children(d)
        Listing(d, folders, files)
    }

    fun entry(id: String): Entry? = synchronized(lock) { v().manifest.byId(id) }

    val accounts: List<AccountConfig> get() = synchronized(lock) { v().accounts.toList() }

    val policy: String get() = v().policy

    val fileCount: Int get() = synchronized(lock) { v().manifest.entries.size }

    /** Machines other than this one in the index's register. */
    val otherMachines: List<String> get() = synchronized(lock) { v().manifest.instances.keys.filter { it != instance }.sorted() }

    /** What the phone can do with an account, for the accounts list. */
    data class AccountState(val config: AccountConfig, val reachable: Boolean, val reason: String?)

    fun accountStates(): List<AccountState> = accounts.map { a ->
        try {
            stores.open(a, instance)
            AccountState(a, true, null)
        } catch (e: Exception) {
            AccountState(a, false, e.message)
        }
    }

    /** Accounts an upload may use from here. */
    fun reachableAccounts(): List<AccountConfig> = accountStates().filter { it.reachable }.map { it.config }

    private fun storeFor(cfg: AccountConfig): ObjectStore = stores.open(cfg, instance) { changed ->
        synchronized(lock) {
            val live = open?.accounts?.firstOrNull { it.id == cfg.id } ?: return@synchronized
            for ((k, value) in changed) live.setOption(k, value)
            open?.persist(instance, stamp = false)
        }
    }

    // ------------------------------------------------------------ folders and names

    fun mkdir(dir: String) = write { it.manifest.mkdir(dir) }

    fun rename(id: String, newName: String) = write { o ->
        val e = requireNotNull(o.manifest.byId(id)) { "no such file" }
        o.manifest.move(id, e.dir, newName)
    }

    /** An empty folder only: a folder with files in it is emptied by deleting them first. */
    fun removeFolder(dir: String) = write { o ->
        val d = Paths.cleanDir(dir)
        require(d != "/") { "the top folder cannot be removed" }
        require(o.manifest.entries.none { it.dir == d || it.dir.startsWith("$d/") }) { "the folder is not empty" }
        o.manifest.removeFolder(d)
    }

    private fun <T> write(change: (OpenVault) -> T): T {
        val result = synchronized(lock) {
            val o = v()
            val before = o.manifest.copy()
            try {
                val r = change(o)
                o.persist(instance)
                r
            } catch (e: Exception) {
                o.manifest = before
                throw e
            }
        }
        requestBackup()
        return result
    }

    // ------------------------------------------------------------ upload

    /** Something to store: read twice, once for the hash and once to cut it. */
    interface Source {
        val name: String
        val size: Long
        fun open(): InputStream
        val modifiedAt: Instant? get() = null
    }

    data class Uploaded(val entry: Entry, val warnings: List<String>)

    fun interface Progress { fun update(done: Long, total: Long) }

    /**
     * `Vault.UploadStream` for one file: the whole-file SHA-256 first, then
     * each chunk compressed, cut k-of-n, sealed and put on its accounts. The
     * file commits if at least k distinct shards landed on every chunk.
     */
    fun upload(dir: String, source: Source, accounts: List<String> = emptyList(), scheme: Scheme? = null, progress: Progress? = null): Uploaded {
        val name = Paths.sanitizeName(source.name)
        val d = Paths.cleanDir(dir)
        synchronized(lock) { require(v().manifest.folderExists(d)) { "no such folder: $d" } }
        val hash = hashOf(source)
        val (o, keyId, dataKey) = synchronized(lock) {
            val o = v()
            Triple(o, o.dataKeyId, o.dataKey.copyOf())
        }
        try {
            val reachable = reachableAccounts()
            val byId = reachable.associateBy { it.id }
            val archiveId = uuidBytes()
            val idHex = archiveId.toHex()
            val seed = java.nio.ByteBuffer.wrap(archiveId, 0, 8).long
            val target = Placement.target(
                reachable = reachable.map { it.id },
                chosen = accounts,
                scheme = scheme,
                defaults = o.defaultAccounts,
                defaultScheme = Scheme.parse(o.defaultScheme),
                policy = o.policy,
                seed = seed,
            )
            val plan = ChunkPlan.of(archiveId, name, hash, source.size, chunkSize, target.scheme)
            val failed = HashMap<Int, String>()
            val sizes = HashMap<Int, Long>()
            val storesFor = target.plan.mapValues { (_, id) -> storeFor(byId.getValue(id)) }
            var done = 0L
            source.open().use { input ->
                for (index in 0 until plan.chunkCount) {
                    val plain = readFully(input, plan.plaintextSize(index))
                    val parts = ChunkCodec.encodeChunk(plan, index, plain, dataKey)
                    plain.fill(0)
                    val futures = target.plan.filterKeys { it !in failed }.map { (shard, _) ->
                        shard to pool.submit(Callable {
                            storesFor.getValue(shard).put(PartKeys.chunkShard(idHex, index, shard), parts[shard - 1])
                            parts[shard - 1].size.toLong()
                        })
                    }
                    for ((shard, f) in futures) {
                        try {
                            sizes[shard] = (sizes[shard] ?: 0) + f.get()
                        } catch (e: Exception) {
                            failed[shard] = "shard $shard on ${byId[target.plan[shard]]?.name}: ${(e.cause ?: e).message}"
                            eraseShard(storesFor.getValue(shard), idHex, shard, index + 1)
                        }
                    }
                    if (target.plan.size - failed.size < target.scheme.data) {
                        for ((shard, s) in storesFor) eraseShard(s, idHex, shard, index + 1)
                        throw java.io.IOException("only ${target.plan.size - failed.size} of the ${target.scheme.data} shards needed could be stored: " +
                            failed.values.joinToString("; "))
                    }
                    done += plan.plaintextSize(index)
                    progress?.update(done, source.size)
                }
            }
            val shards = target.plan.filterKeys { it !in failed }.toSortedMap().map { (part, id) ->
                val cfg = byId.getValue(id)
                Shard(part, cfg.id, cfg.name, cfg.kind, PartKeys.chunkShard(idHex, 0, part), sizes[part] ?: 0)
            }
            val now = Instant.now()
            val warnings = ArrayList(failed.values)
            val entry = synchronized(lock) {
                val m = v().manifest
                val finalName = m.uniqueName(d, name)
                val e = Entry.create(
                    id = UUID.randomUUID().toString(), dir = d, name = finalName, size = source.size,
                    hash = hash.toHex(), mime = Mime.of(finalName), archiveId = idHex, keyId = keyId,
                    now = now, modified = source.modifiedAt ?: now, shards = shards,
                    chunkSize = plan.chunkSize.toLong(), chunkCount = plan.chunkCount, scheme = target.scheme,
                )
                m.add(e)
                try {
                    v().persist(instance)
                } catch (ex: Exception) {
                    m.remove(e.id)
                    for ((shard, s) in storesFor) eraseShard(s, idHex, shard, plan.chunkCount)
                    throw ex
                }
                e
            }
            val stored = shards.map { it.part }.toSet().size
            if (stored < target.scheme.total) {
                warnings += "stored $stored of the ${target.scheme.total} shards ${target.scheme} calls for — the file is recoverable, " +
                    "but only ${stored - target.scheme.data} more account(s) can go dark before it is not"
            }
            requestBackup()
            return Uploaded(entry, warnings)
        } finally {
            dataKey.fill(0)
        }
    }

    private fun eraseShard(store: ObjectStore, idHex: String, shard: Int, chunks: Int) {
        for (i in 0 until chunks) runCatching { store.delete(PartKeys.chunkShard(idHex, i, shard)) }
    }

    private fun hashOf(source: Source): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        source.open().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                total += n
            }
        }
        require(total == source.size) { "the file changed size while it was read (${source.size} then $total bytes)" }
        return md.digest()
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw java.io.IOException("the file ended early, at ${off} of $n bytes of a chunk")
            off += r
        }
        return out
    }

    // ------------------------------------------------------------ download

    class Unreadable(message: String) : Exception(message)

    /**
     * `ChunkedReader` read end to end: each chunk rebuilt from the first k
     * good shards to arrive (a race, not a sequence), then the whole file
     * held to its SHA-256.
     */
    fun download(id: String, out: OutputStream, progress: Progress? = null) {
        val (entry, key, configs) = synchronized(lock) {
            val o = v()
            val e = o.manifest.byId(id) ?: throw IllegalArgumentException("no such file")
            if (!e.chunked) throw Unreadable("${e.name} was stored before chunking; convert it on a server first (sand vault convert)")
            val k = o.dataKeyFor(e.keyId) ?: throw Unreadable("this file is recorded under a data key this vault does not hold (a sub vault's, or one retired)")
            Triple(e, k, o.accounts.associateBy { it.id })
        }
        try {
            val stores = HashMap<String, ObjectStore>()
            val reasons = ArrayList<String>()
            for (s in entry.shards) {
                val cfg = configs[s.providerId]
                if (cfg == null) { reasons += "${s.providerName} is no longer connected"; continue }
                try { stores[s.providerId] = storeFor(cfg) } catch (e: Exception) { reasons += "${cfg.name}: ${e.message}" }
            }
            val md = MessageDigest.getInstance("SHA-256")
            var done = 0L
            for (index in 0 until entry.chunkCount) {
                val chunk = gather(entry, index, key, stores, reasons)
                md.update(chunk)
                out.write(chunk)
                done += chunk.size
                progress?.update(done, entry.size)
            }
            if (done != entry.size) throw Unreadable("${entry.name} rebuilt to $done bytes, expected ${entry.size}")
            if (entry.hash.isNotEmpty() && !md.digest().toHex().equals(entry.hash, ignoreCase = true)) {
                throw Unreadable("${entry.name} rebuilt to different bytes than were stored (SHA-256 mismatch)")
            }
        } finally {
            key.fill(0)
        }
    }

    /** One chunk, by the race `gatherChunk` runs. */
    private fun gather(entry: Entry, index: Int, key: ByteArray, stores: Map<String, ObjectStore>, reasons: List<String>): ByteArray {
        val scheme = entry.scheme
        val idBytes = entry.archiveId.hexToBytes()
        val cs = ExecutorCompletionService<OpenedShard>(pool)
        val futures = ArrayList<Future<OpenedShard>>()
        val failures = ArrayList<String>(reasons)
        for (s in entry.shards.distinctBy { it.part }) {
            val store = stores[s.providerId] ?: continue
            futures += cs.submit {
                val blob = store.get(PartKeys.chunkShard(entry.archiveId, index, s.part))
                val shard = ChunkCodec.openShard(blob, key)
                if (!shard.header.archiveId.contentEquals(idBytes) || shard.header.chunkIndex != index || shard.header.part != s.part) {
                    throw IllegalStateException("object is not shard ${s.part} of chunk $index")
                }
                shard
            }
        }
        val good = ArrayList<OpenedShard>()
        try {
            var pending = futures.size
            while (pending > 0 && good.size < scheme.data) {
                val f = cs.take()
                pending--
                try { good += f.get() } catch (e: Exception) { failures += "chunk $index: ${(e.cause ?: e).message}" }
            }
        } finally {
            futures.forEach { it.cancel(true) }
        }
        if (good.size < scheme.data) {
            throw Unreadable("chunk $index of ${entry.name} needs ${scheme.data} good shards and ${good.size} answered — " +
                failures.distinct().joinToString("; "))
        }
        return ChunkCodec.assemble(good).data
    }

    // ------------------------------------------------------------ delete

    /** `Vault.Delete`: every part on every connected account, the replica's too, then the row. */
    fun delete(id: String): List<String> {
        val (entry, configs) = synchronized(lock) {
            val o = v()
            (o.manifest.byId(id) ?: throw IllegalArgumentException("no such file")) to o.accounts.associateBy { it.id }
        }
        val warnings = ArrayList<String>()
        warnings += eraseObjects(entry.archiveId, maxOf(entry.chunkCount, 1), entry.chunked, entry.shards, configs, replica = false)
        entry.replica?.let { r ->
            val shards = r.array("shards")?.mapNotNull { (it as? JsonObject)?.let(Shard::of) } ?: emptyList()
            warnings += eraseObjects(r.string("archive_id").orEmpty(), maxOf(r.int("chunk_count") ?: 1, 1), (r.int("chunk_count") ?: 0) > 0, shards, configs, replica = true)
        }
        write { it.manifest.remove(id) }
        return warnings
    }

    private fun eraseObjects(archiveId: String, chunks: Int, chunked: Boolean, shards: List<Shard>, configs: Map<String, AccountConfig>, replica: Boolean): List<String> {
        val warnings = ArrayList<String>()
        val futures = shards.map { s ->
            s to pool.submit(Callable {
                val base = configs[s.providerId] ?: throw IllegalStateException("account \"${s.providerName}\" is no longer connected")
                val cfg = if (replica) base.atReplicaFolder() ?: throw IllegalStateException("${base.name} has no replica folder") else base
                val store = storeFor(cfg)
                if (chunked) for (i in 0 until chunks) store.delete(PartKeys.chunkShard(archiveId, i, s.part))
                else store.delete(s.key.ifEmpty { PartKeys.shard(archiveId, s.part) })
            })
        }
        for ((s, f) in futures) {
            try { f.get() } catch (e: Exception) { warnings += "part ${s.part} left behind on ${s.providerName}: ${(e.cause ?: e).message}" }
        }
        return warnings
    }

    // ------------------------------------------------------------ accounts

    /**
     * `AddProvider`: a fresh ID, the backend's defaults, the machine for a
     * local folder, and a ping before anything is written.
     */
    fun addAccount(kind: String, name: String, options: Map<String, String>): AccountConfig {
        val label = name.trim().ifEmpty { Stores.label(kind) }
        synchronized(lock) {
            require(v().accounts.none { it.name.equals(label, ignoreCase = true) }) { "an account named \"$label\" is already connected" }
        }
        val cfg = AccountConfig.create(kind, label, Stores.withDefaults(kind, options), if (kind in AccountConfig.LOCAL_KINDS) instance else "")
        val store = stores.open(cfg, instance)
        try {
            store.ping()
        } catch (e: Exception) {
            throw java.io.IOException("could not connect to $label: ${e.message}", e)
        }
        synchronized(lock) {
            val o = v()
            o.accounts += cfg
            try {
                o.persist(instance)
            } catch (e: Exception) {
                o.accounts.remove(cfg)
                throw e
            }
        }
        requestBackup()
        return cfg
    }

    /**
     * Disconnect an account that holds nothing. The server's disconnect also
     * re-plans the files whose parts are on it; the phone's refuses instead.
     */
    fun removeAccount(id: String) {
        synchronized(lock) {
            val o = v()
            val cfg = o.accounts.firstOrNull { it.id == id } ?: throw IllegalArgumentException("no such account")
            val holding = o.manifest.entries.count { e ->
                e.shards.any { it.providerId == id } ||
                    (e.replica?.array("shards")?.any { (it as? JsonObject)?.string("provider_id") == id } == true)
            }
            require(holding == 0) {
                "${cfg.name} holds parts of $holding file(s). Move them off it from a server (Relocate), or delete them, before disconnecting it here."
            }
            require(o.manifest.raw.obj("thumbs")?.values?.none { pack ->
                (pack as? JsonObject)?.array("shards")?.any { (it as? JsonObject)?.string("provider_id") == id } == true
            } != false) { "${cfg.name} holds thumbnails; disconnect it from a server" }
            o.accounts.remove(cfg)
            val defaults = o.defaultAccounts.filter { it != id }
            o.setClear("default_accounts", if (defaults.isEmpty()) null else J.strings(defaults))
            if (defaults.isEmpty()) o.setClear("default_scheme", null)
            o.persist(instance)
        }
        requestBackup()
    }

    // ------------------------------------------------------------ the index on the accounts

    data class SyncResult(val adopted: Boolean, val diverged: List<String>, val warnings: List<String>)

    /**
     * `pullIndex`, the half the phone can do: take a copy of the index
     * another machine wrote when it has seen everything this one has (its
     * clock is ahead). Two copies that each have writes the other lacks are
     * left for a machine that can merge them (any SAND server sharing this
     * vault does, every five minutes); the phone carries on with its own.
     */
    fun pull(): SyncResult {
        val (o, vaultKey) = synchronized(lock) { v().let { it to it.vaultKey.copyOf() } }
        try {
            if (o.backupDisabled) return SyncResult(false, emptyList(), listOf("the index backup is off, so there are no copies to read"))
            val warnings = ArrayList<String>()
            val copies = ArrayList<Pair<AccountConfig, ManifestBackup.Snapshot>>()
            for (cfg in reachableAccounts()) {
                try {
                    val data = storeFor(cfg).get(PartKeys.BACKUP)
                    copies += cfg to ManifestBackup.openWithKey(data, vaultKey)
                } catch (e: ObjectNotFound) {
                } catch (e: VaultFile.WrongPassword) {
                } catch (e: Exception) {
                    warnings += "${cfg.name}: ${e.message}"
                }
            }
            val diverged = ArrayList<String>()
            synchronized(lock) {
                val live = v()
                var current = live.manifest
                var from: ManifestBackup.Snapshot? = null
                for ((cfg, snap) in copies) {
                    val theirs = snap.manifest
                    if ((theirs.clock[instance] ?: 0) > (current.clock[instance] ?: 0)) {
                        warnings += "another machine writes this vault's index under this phone's name, \"$instance\" (read from ${cfg.name}) — give one of them another name"
                        continue
                    }
                    when (Manifest.compareClocks(current.clock, theirs.clock)) {
                        ClockOrder.BEFORE -> { current = theirs; from = snap }
                        ClockOrder.CONCURRENT -> diverged += cfg.name
                        else -> {}
                    }
                }
                val snap = from ?: return SyncResult(false, diverged.distinct(), warnings)
                val own = live.manifest.instances[instance]
                adoptKeys(live, snap)
                adoptSubVaultRecords(live, snap)
                live.manifest = current
                val joined = own != null
                if (own != null) {
                    val reg = LinkedHashMap(current.raw.obj("instances") ?: emptyMap())
                    reg[instance] = JsonObject(own)
                    current.raw["instances"] = JsonObject(reg)
                }
                live.persist(instance, stamp = !joined)
            }
            return SyncResult(true, diverged.distinct(), warnings)
        } finally {
            vaultKey.fill(0)
        }
    }

    /** `adoptKeysLocked`: every generation the copy carries that this vault lacks, kept as retired. */
    private fun adoptKeys(o: OpenVault, snap: ManifestBackup.Snapshot) {
        val keys = snap.retiredKeys.toMutableMap()
        if (snap.keyId.isNotEmpty()) keys[snap.keyId] = snap.dataKey
        var changed = false
        for ((id, key) in keys) {
            if (id == o.dataKeyId || o.retired.containsKey(id) || key.size != VaultFile.DATA_KEY_SIZE) continue
            o.retired[id] = key
            changed = true
        }
        if (changed) {
            val wrapped = o.retired.entries.sortedBy { it.key }.map { (id, key) ->
                JsonObject(linkedMapOf("id" to J.str(id), "key" to Sealed.seal(o.vaultKey, key)))
            }
            o.setClear("retired_keys", JsonArray(wrapped))
        }
    }

    /** `adoptSubVaultsLocked`, the adding half: a sub vault made elsewhere arrives here shut. */
    private fun adoptSubVaultRecords(o: OpenVault, snap: ManifestBackup.Snapshot) {
        val mine = (o.store.raw["sub_vaults"] as? JsonArray)?.toMutableList() ?: mutableListOf()
        val ids = mine.mapNotNull { (it as? JsonObject)?.string("id") }.toSet()
        val added = snap.subVaults.filter { (it as? JsonObject)?.string("id") !in ids }
        if (added.isNotEmpty()) o.setClear("sub_vaults", JsonArray(mine + added))
    }

    data class BackupResult(val written: Int, val warnings: List<String>)

    /**
     * `SyncManifestBackup`: seal the snapshot under the vault key and put it
     * on every account this phone reaches, refusing where the server refuses
     * (redundant placement on fewer than three accounts; an account holding
     * another vault's copy, unless [force]).
     */
    fun pushBackup(force: Boolean = false): BackupResult {
        if (synchronized(lock) { v().backupDisabled }) return BackupResult(0, emptyList())
        if (synchronized(lock) { v().manifest.instances.keys.any { it != instance } } && !force) runCatching { pull() }
        val (blob, vaultKey, forced, salt) = synchronized(lock) {
            val o = v()
            if (o.policy == Placement.REDUNDANT && o.accounts.size < 3) {
                return BackupResult(0, listOf("the redundant policy with ${o.accounts.size} connected account(s) puts enough parts of a file on one account to rebuild it, so the index backup is not written"))
            }
            Quad(ManifestBackup.sealFor(o), o.vaultKey.copyOf(), force || o.backupNeedsForce, o.saltB64)
        }
        try {
            val warnings = ArrayList<String>()
            var written = 0
            val targets = reachableAccounts()
            val futures = targets.map { cfg ->
                cfg to pool.submit(Callable {
                    val store = storeFor(cfg)
                    if (!forced) {
                        val existing = try { store.get(PartKeys.BACKUP) } catch (e: ObjectNotFound) { null }
                        if (existing != null && ManifestBackup.isBackup(existing) && !ManifestBackup.opensWith(existing, vaultKey)) {
                            throw IllegalStateException("${cfg.name} already holds another vault's recovery backup, so it was left alone")
                        }
                    }
                    store.put(PartKeys.BACKUP, blob)
                })
            }
            for ((cfg, f) in futures) {
                try { f.get(); written++ } catch (e: Exception) { warnings += "manifest backup on ${cfg.name}: ${(e.cause ?: e).message}" }
            }
            if (warnings.isEmpty() && targets.size == synchronized(lock) { v().accounts.size }) {
                synchronized(lock) {
                    val o = open ?: return@synchronized
                    if (o.backupNeedsForce && o.saltB64 == salt) {
                        o.setClear("backup_needs_force", null)
                        o.setClear("previous_backup_salts", null)
                        o.persist(instance, stamp = false)
                    }
                }
            }
            return BackupResult(written, warnings.sorted())
        } finally {
            vaultKey.fill(0)
        }
    }

    @Volatile var lastBackupWarnings: List<String> = emptyList()
        private set

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "sand-backup").apply { isDaemon = true } }
    private val backupGate = Any()
    private var pending: java.util.concurrent.ScheduledFuture<*>? = null

    /** The index changed: push it once the burst is over (`backuppace.go`, in its simplest form). */
    fun requestBackup() {
        if (backupDelayMs <= 0) { backupQuietly(); return }
        synchronized(backupGate) {
            if (pending?.isDone == false) return
            pending = scheduler.schedule({ backupQuietly() }, backupDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    private fun backupQuietly() {
        if (!unlocked) return
        lastBackupWarnings = try { pushBackup().warnings } catch (e: Exception) { listOf(e.message ?: e.toString()) }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    // ------------------------------------------------------------ the recovery kit

    data class KitResult(
        val accounts: List<Pair<AccountConfig, String?>>,
        val files: Int,
        val indexFrom: String,
        val passwordChanged: Boolean,
        val warnings: List<String>,
    )

    /**
     * `ImportKit` as a recovery (not a second machine): a new vault under
     * [password] with a fresh salt, the kit's data keys, accounts under their
     * own IDs, the newest index the kit's vault key opens on the accounts,
     * and the copies on the accounts claimed for this vault.
     */
    fun importKit(kit: RecoveryKit.Kit, password: String, replace: Boolean = false): KitResult {
        require(password.isNotBlank()) { "choose a password for the recovered vault" }
        synchronized(lock) {
            if (file.exists()) {
                require(replace) { "there is already a vault on this phone; importing a kit replaces it" }
            }
        }
        val snap0 = kit.snapshot
        val dataKey0 = snap0.dataKey
        require(dataKey0.size == VaultFile.DATA_KEY_SIZE) { "this kit carries no usable data key" }
        if (file.exists()) {
            val aside = File(file.parentFile, file.name + ".replaced-" + System.currentTimeMillis())
            require(file.renameTo(aside)) { "could not set the old vault file aside" }
        }
        val o = VaultFile.create(file, password, snap0.policy)
        val warnings = ArrayList<String>()
        synchronized(lock) {
            open?.lock()
            open = o
            o.setClear("default_accounts", kit.defaultAccounts.takeIf { it.isNotEmpty() }?.let(J::strings))
            o.setClear("default_scheme", kit.defaultScheme.takeIf { it.isNotEmpty() }?.let(J::str))
            if (kit.backupDisabled) o.setClear("manifest_backup_disabled", J.bool(true))
            kit.backupDelay?.let { o.setClear("manifest_backup_delay_seconds", it) }
            if (!kit.backupDisabled) o.setClear("backup_needs_force", J.bool(true))
            if (kit.movieApiKey.isNotEmpty()) {
                o.setClear("settings", Sealed.sealJson(o.vaultKey, JsonObject(mapOf("movie_api_key" to J.str(kit.movieApiKey)))))
            }
            for (a in kit.accounts) o.accounts += a
            o.persist(instance, stamp = false)
        }
        val results = kit.accounts.map { a ->
            a to try {
                storeFor(a).ping(); null
            } catch (e: Exception) {
                e.message ?: "unreachable"
            }
        }
        val reachable = results.filter { it.second == null }.map { it.first }
        var snapshot = snap0
        var source = "the kit"
        var passwordChanged = false
        val carried = kit.vaultKey
        if (carried != null && reachable.isNotEmpty()) {
            var looked = 0
            var refused = 0
            for (cfg in reachable) {
                val data = try { storeFor(cfg).get(PartKeys.BACKUP) } catch (e: Exception) { continue }
                looked++
                try {
                    val s = ManifestBackup.openWithKey(data, carried)
                    if ((s.createdAt ?: Instant.EPOCH) > (snapshot.createdAt ?: Instant.EPOCH)) { snapshot = s; source = cfg.name }
                } catch (e: Exception) {
                    refused++
                }
            }
            if (looked > 0 && refused == looked) {
                passwordChanged = true
                warnings += "the copies of the index on the accounts no longer open with this kit (the vault password changed after it was made), so the kit's own index was used"
            }
            carried.fill(0)
        }
        synchronized(lock) {
            installIndex(o, snapshot)
            o.persist(instance)
        }
        val pushed = pushBackup(force = true)
        warnings += pushed.warnings
        return KitResult(results, o.manifest.entries.size, source, passwordChanged, warnings)
    }

    /** `installKitIndex`: the index fields a recovery takes, the keys it names, the sub-vault records. */
    private fun installIndex(o: OpenVault, snap: ManifestBackup.Snapshot) {
        val from = snap.manifest.raw
        val m = Manifest.empty().raw
        for (k in listOf("entries", "folders", "thumbs", "movie_folders", "movies", "folder_art", "automations", "repos",
            "replication", "replicated_folders", "rekey", "sub_vaults", "clock", "tombstones", "folder_tombstones")) {
            from[k]?.let { m[k] = it }
        }
        o.manifest = Manifest(m)
        val dk = snap.dataKey
        require(dk.size == VaultFile.DATA_KEY_SIZE) { "this index carries no usable data key" }
        if (snap.keyId != o.dataKeyId) {
            o.retired[o.dataKeyId] = o.dataKey
            o.dataKey = dk
            o.dataKeyId = snap.keyId
        }
        for ((id, key) in snap.retiredKeys) if (!o.retired.containsKey(id) && id != o.dataKeyId) o.retired[id] = key
        o.retired.remove(o.dataKeyId)
        o.setClear("data_key", Sealed.seal(o.vaultKey, o.dataKey))
        o.setClear("data_key_id", J.str(o.dataKeyId))
        val wrapped = o.retired.entries.sortedBy { it.key }.map { (id, key) ->
            JsonObject(linkedMapOf<String, JsonElement>("id" to J.str(id), "key" to Sealed.seal(o.vaultKey, key)))
        }
        o.setClear("retired_keys", if (wrapped.isEmpty()) null else JsonArray(wrapped))
        o.setClear("sub_vaults", snap.subVaults.takeIf { it.isNotEmpty() })
    }

    fun close() {
        lock()
        pool.shutdownNow()
        scheduler.shutdownNow()
    }

    companion object {
        fun uuidBytes(): ByteArray {
            val u = UUID.randomUUID()
            return java.nio.ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
        }
    }
}

/** `DetectMIME`'s extension half: the types a phone is asked to open. */
object Mime {
    private val types = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp",
        "heic" to "image/heic", "heif" to "image/heif", "bmp" to "image/bmp", "svg" to "image/svg+xml",
        "mp4" to "video/mp4", "m4v" to "video/x-m4v", "mov" to "video/quicktime", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "flac" to "audio/flac", "ogg" to "audio/ogg", "wav" to "audio/wav",
        "pdf" to "application/pdf", "zip" to "application/zip", "txt" to "text/plain; charset=utf-8",
        "md" to "text/markdown; charset=utf-8", "json" to "application/json", "csv" to "text/csv; charset=utf-8",
        "html" to "text/html; charset=utf-8", "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    )

    fun of(name: String): String = types[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

    fun isImage(name: String, mime: String = of(name)): Boolean =
        mime.startsWith("image/") && !mime.contains("svg") && !mime.contains("heic") && !mime.contains("heif")
}
