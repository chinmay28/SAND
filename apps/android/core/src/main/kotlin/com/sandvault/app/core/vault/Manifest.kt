package com.sandvault.app.core.vault

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Duration
import java.time.Instant

/** Where one shard of a file was placed (`vault.Shard`). */
data class Shard(
    val part: Int,
    val providerId: String,
    val providerName: String,
    val providerKind: String,
    /** The object of chunk zero; the others follow from [PartKeys.chunkShard]. */
    val key: String,
    /** The total this shard occupies across every chunk. */
    val size: Long,
) {
    fun toJson(): JsonObject = JsonObject(linkedMapOf(
        "part" to J.num(part), "provider_id" to J.str(providerId), "provider_name" to J.str(providerName),
        "provider_kind" to J.str(providerKind), "key" to J.str(key), "size" to J.num(size),
    ))

    companion object {
        fun of(m: Map<String, JsonElement>) = Shard(
            part = m.int("part") ?: 0,
            providerId = m.string("provider_id") ?: "",
            providerName = m.string("provider_name") ?: "",
            providerKind = m.string("provider_kind") ?: "",
            key = m.string("key") ?: "",
            size = m.long("size") ?: 0,
        )
    }
}

/**
 * One stored file (`vault.Entry`), backed by its JSON object so that every
 * field the phone does not know about survives being written back.
 */
class Entry internal constructor(internal val raw: MutableMap<String, JsonElement>) {
    val id: String get() = raw.string("id") ?: ""
    val dir: String get() = raw.string("dir") ?: "/"
    val name: String get() = raw.string("name") ?: ""
    val size: Long get() = raw.long("size") ?: 0
    val hash: String get() = raw.string("hash") ?: ""
    val mime: String get() = raw.string("mime") ?: ""
    val archiveId: String get() = raw.string("archive_id") ?: ""
    val keyId: String get() = raw.string("key_id") ?: ""
    val chunkSize: Long get() = raw.long("chunk_size") ?: 0
    val chunkCount: Int get() = raw.int("chunk_count") ?: 0
    val createdAt: Instant? get() = raw.time("created_at")
    val modifiedAt: Instant? get() = raw.time("modified_at")
    val shards: List<Shard> get() = raw.array("shards")?.mapNotNull { (it as? JsonObject)?.let(Shard::of) } ?: emptyList()

    /** The second, independent placement, if the file has one. */
    val replica: Map<String, JsonElement>? get() = raw.obj("replica")

    val path: String get() = Paths.join(dir, name)

    /** `Entry.Scheme`: a file recorded before schemes is 2-of-3. */
    val scheme: Scheme get() {
        val k = raw.int("data_shards") ?: 0
        val n = raw.int("total_shards") ?: 0
        return if (k <= 0 || n <= 0) Scheme.LEGACY else Scheme(k, n)
    }

    /** `Entry.Chunked`: stored as independently readable chunks. */
    val chunked: Boolean get() = chunkCount > 0 && chunkSize > 0

    val redundancy: Int get() = shards.map { it.part }.toSet().size
    val recoverable: Boolean get() = redundancy >= scheme.data

    internal fun set(key: String, value: JsonElement) { raw[key] = value }

    internal fun json(): JsonObject = JsonObject(raw)

    internal fun fingerprint(): Int {
        val plain = LinkedHashMap(raw)
        plain.remove("indexed_at")
        plain.remove("placed_at")
        return J.encode(JsonObject(plain)).contentHashCode()
    }

    internal fun placementFingerprint(): Int {
        val keys = listOf("size", "hash", "archive_id", "key_id", "shards", "chunk_size", "chunk_count",
            "data_shards", "total_shards", "replica")
        return J.encode(JsonObject(keys.associateWith { raw[it] ?: JsonPrimitive("") })).contentHashCode()
    }

    companion object {
        /** A new row in the shape `commitUpload` writes. */
        fun create(
            id: String, dir: String, name: String, size: Long, hash: String, mime: String, archiveId: String,
            keyId: String, now: Instant, modified: Instant, shards: List<Shard>, chunkSize: Long, chunkCount: Int,
            scheme: Scheme,
        ): Entry {
            val m = linkedMapOf<String, JsonElement>(
                "id" to J.str(id), "dir" to J.str(dir), "name" to J.str(name), "size" to J.num(size),
                "hash" to J.str(hash), "mime" to J.str(mime), "archive_id" to J.str(archiveId),
                "created_at" to J.time(now), "modified_at" to J.time(modified),
                "shards" to JsonArray(shards.map { it.toJson() }),
            )
            if (keyId.isNotEmpty()) m["key_id"] = J.str(keyId)
            m["chunk_size"] = J.num(chunkSize)
            m["chunk_count"] = J.num(chunkCount)
            m["data_shards"] = J.num(scheme.data)
            m["total_shards"] = J.num(scheme.total)
            return Entry(m)
        }
    }
}

/** `vault.CleanDir`, `JoinPath` and `SanitizeName`. */
object Paths {
    fun cleanDir(input: String): String {
        var p = input.replace('\\', '/').trim()
        if (p.isEmpty()) return "/"
        if (!p.startsWith("/")) p = "/$p"
        val out = ArrayList<String>()
        for (seg in p.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out += seg
            }
        }
        return if (out.isEmpty()) "/" else "/" + out.joinToString("/")
    }

    fun join(dir: String, name: String): String {
        val d = cleanDir(dir)
        return if (d == "/") "/$name" else "$d/$name"
    }

    fun parent(path: String): String {
        val c = cleanDir(path)
        if (c == "/") return "/"
        val i = c.lastIndexOf('/')
        return if (i <= 0) "/" else c.substring(0, i)
    }

    fun base(path: String): String = cleanDir(path).substringAfterLast('/')

    /** `SanitizeName`: the last path segment, never empty, `.`, `..` or containing NUL. */
    fun sanitizeName(input: String): String {
        val n = input.replace('\\', '/').trim()
        val trimmed = n.trimEnd('/')
        val name = if (trimmed.isEmpty()) n else trimmed.substringAfterLast('/')
        require(name.isNotEmpty() && name != "." && name != ".." && name != "/") { "invalid name \"$input\"" }
        require(!name.contains('\u0000')) { "invalid name: contains a null byte" }
        return name
    }
}

/**
 * The vault's index (`vault.Manifest`), kept as its JSON object.
 *
 * The phone changes entries, folders, tombstones and the multi-machine
 * bookkeeping (clock, register, stamps); everything else — thumbnails, film
 * details, automations, replication, sub-vault records, the rekey plan —
 * passes through untouched, and per-file records are dropped with the file
 * they describe, as the Go delete does.
 */
class Manifest internal constructor(internal val raw: MutableMap<String, JsonElement>) {
    val entries: MutableList<Entry> = (raw.array("entries") ?: emptyList())
        .mapNotNull { (it as? JsonObject)?.let { o -> Entry(LinkedHashMap(o)) } }.toMutableList()

    val folders: MutableList<String> = raw.stringList("folders").toMutableList()

    private var known: Map<String, Pair<Int, Int>> = fingerprints()

    val updatedAt: Instant? get() = raw.time("updated_at")

    val clock: Map<String, Long>
        get() = raw.obj("clock")?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.toLongOrNull()?.let { k to it } }?.toMap() ?: emptyMap()

    /** Machines that have written this index, by name. */
    val instances: Map<String, Map<String, JsonElement>>
        get() = raw.obj("instances")?.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }?.toMap() ?: emptyMap()

    private fun fingerprints() = entries.associate { it.id to (it.fingerprint() to it.placementFingerprint()) }

    fun byId(id: String): Entry? = entries.firstOrNull { it.id == id }

    fun byPath(full: String): Entry? {
        val c = Paths.cleanDir(full)
        val dir = Paths.parent(c)
        val name = c.substringAfterLast('/')
        return entries.firstOrNull { it.dir == dir && it.name == name }
    }

    /** `Manifest.FolderExists`. */
    fun folderExists(dir: String): Boolean {
        val d = Paths.cleanDir(dir)
        if (d == "/") return true
        if (folders.contains(d)) return true
        val prefix = "$d/"
        return entries.any { it.dir == d || it.dir.startsWith(prefix) }
    }

    /** `Manifest.Children`: subfolder names, sorted, and the files in [dir], by lower-cased name. */
    fun children(dir: String): Pair<List<String>, List<Entry>> {
        val d = Paths.cleanDir(dir)
        val prefix = if (d == "/") "/" else "$d/"
        val seen = LinkedHashSet<String>()
        fun add(candidate: String) {
            if (candidate == d || !candidate.startsWith(prefix)) return
            val rest = candidate.removePrefix(prefix)
            val name = rest.substringBefore('/')
            if (name.isNotEmpty()) seen += name
        }
        for (f in folders) add(f)
        val files = ArrayList<Entry>()
        for (e in entries) {
            add(e.dir)
            if (e.dir == d) files += e
        }
        return seen.sorted() to files.sortedBy { it.name.lowercase() }
    }

    /** `Manifest.Mkdir`: every missing ancestor becomes an explicit folder. */
    fun mkdir(dir: String) {
        val d = Paths.cleanDir(dir)
        if (d == "/") return
        var built = ""
        val missing = ArrayList<String>()
        for (segment in d.removePrefix("/").split('/')) {
            require(segment.isNotEmpty()) { "invalid folder path \"$d\"" }
            Paths.sanitizeName(segment)
            built += "/$segment"
            require(byPath(built) == null) { "a file already exists at $built" }
            if (!folders.contains(built)) missing += built
        }
        if (missing.isEmpty()) return
        folders += missing
        folders.sort()
        val stones = mapOf("folder_tombstones")
        for (f in missing) stones.remove(f)
        putMap("folder_tombstones", stones)
    }

    /** `Manifest.add`: a row at a taken path replaces it (and tombstones the old ID). */
    fun add(entry: Entry) {
        val stones = mapOf("tombstones")
        stones.remove(entry.id)
        val i = entries.indexOfFirst { it.dir == entry.dir && it.name == entry.name }
        if (i >= 0) {
            if (entries[i].id != entry.id) stones[entries[i].id] = J.time(Instant.now())
            entries[i] = entry
        } else {
            entries += entry
        }
        putMap("tombstones", stones)
    }

    /** `Manifest.remove` plus the per-file records a delete forgets. */
    fun remove(id: String): Boolean {
        val i = entries.indexOfFirst { it.id == id }
        if (i < 0) return false
        entries.removeAt(i)
        val stones = mapOf("tombstones")
        stones[id] = J.time(Instant.now())
        putMap("tombstones", stones)
        forget(id)
        return true
    }

    /** `forgetMovies`, `forgetRepos` and `forgetFolderArt` for one file ID. */
    private fun forget(id: String) {
        for (key in listOf("movies", "repos")) {
            val m = mapOf(key)
            if (m.remove(id) != null) putMap(key, m)
        }
        val art = mapOf("folder_art")
        if (art.entries.removeAll { (it.value as? JsonPrimitive)?.content == id }) putMap("folder_art", art)
    }

    /** `Manifest.removeFolders`: the folder and everything under it, tombstoned. */
    fun removeFolder(dir: String) {
        val d = Paths.cleanDir(dir)
        val prefix = "$d/"
        val stones = mapOf("folder_tombstones")
        val now = J.time(Instant.now())
        folders.removeAll { f -> (f == d || f.startsWith(prefix)).also { if (it) stones[f] = now } }
        putMap("folder_tombstones", stones)
    }

    /** `Manifest.uniqueName`: "name (2).ext", "name (3).ext"… */
    fun uniqueName(dir: String, name: String): String {
        if (byPath(Paths.join(dir, name)) == null) return name
        val dot = name.lastIndexOf('.')
        val (stem, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
        for (i in 2 until 1000) {
            val candidate = "$stem ($i)$ext"
            if (byPath(Paths.join(dir, candidate)) == null) return candidate
        }
        return "$stem-${System.nanoTime()}$ext"
    }

    /** Rename or move one row (`Vault.Move`, the index half). */
    fun move(id: String, newDir: String, newName: String) {
        val e = requireNotNull(byId(id)) { "no such file: $id" }
        val dir = Paths.cleanDir(newDir)
        val name = Paths.sanitizeName(newName)
        val other = byPath(Paths.join(dir, name))
        require(other == null || other.id == id) { "something is already called $name there" }
        e.set("dir", J.str(dir))
        e.set("name", J.str(name))
    }

    /**
     * This machine's mark on a write (`persistIndexLocked` with stamp): the
     * rows that changed get `indexed_at` (and `placed_at` when their bytes
     * moved), the clock counts the write, the register says who wrote it.
     */
    fun stamp(now: Instant, instance: String, reachable: List<String>, phone: Boolean) {
        raw["updated_at"] = J.time(now)
        for (e in entries) {
            val was = known[e.id]
            if (was == null || was.first != e.fingerprint() || J.isZeroTime(e.raw.time("indexed_at"))) {
                e.set("indexed_at", J.time(now))
            }
            if (was == null || was.second != e.placementFingerprint() || J.isZeroTime(e.raw.time("placed_at"))) {
                e.set("placed_at", J.time(now))
            }
        }
        if (instance.isNotEmpty()) {
            val clock = mapOf("clock")
            val n = (clock[instance] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0
            clock[instance] = J.num(n + 1)
            putMap("clock", clock)

            val reg = mapOf("instances")
            val me = linkedMapOf<String, JsonElement>(
                "name" to J.str(instance), "last_seen" to J.time(now), "accounts" to J.strings(reachable.sorted()),
            )
            if (phone) me["phone"] = J.bool(true)
            reg[instance] = JsonObject(me)
            putMap("instances", reg)
        }
        prune("tombstones", now)
        prune("folder_tombstones", now)
        known = fingerprints()
    }

    private fun prune(key: String, now: Instant) {
        val stones = mapOf(key)
        val before = stones.size
        stones.entries.removeAll { (_, v) ->
            val at = (v as? JsonPrimitive)?.content?.let(J::parseTime) ?: return@removeAll false
            Duration.between(at, now) > TOMBSTONE_LIFETIME
        }
        if (stones.size != before) putMap(key, stones)
    }

    private fun mapOf(key: String): MutableMap<String, JsonElement> = LinkedHashMap(raw.obj(key) ?: emptyMap())

    private fun putMap(key: String, m: Map<String, JsonElement>) {
        if (m.isEmpty()) raw.remove(key) else raw[key] = JsonObject(m)
    }

    fun toJson(): JsonObject {
        raw["entries"] = JsonArray(entries.map { it.json() })
        raw["folders"] = J.strings(folders)
        if (!raw.containsKey("updated_at")) raw["updated_at"] = J.str(J.ZERO_TIME)
        return JsonObject(LinkedHashMap(raw))
    }

    /** A copy that shares nothing with this one. */
    fun copy(): Manifest = of(J.parse(String(J.encode(toJson()), Charsets.UTF_8)))

    companion object {
        val TOMBSTONE_LIFETIME: Duration = Duration.ofDays(90)

        fun empty(): Manifest = Manifest(linkedMapOf(
            "entries" to JsonArray(emptyList()), "folders" to JsonArray(emptyList()), "updated_at" to J.str(J.ZERO_TIME),
        ))

        fun of(e: JsonElement): Manifest = Manifest((e as? JsonObject)?.let { LinkedHashMap(it) } ?: linkedMapOf())

        /** `compareClocks`: how [a] stands against [b]. */
        fun compareClocks(a: Map<String, Long>, b: Map<String, Long>): ClockOrder {
            val aAhead = a.any { (k, n) -> n > (b[k] ?: 0) }
            val bAhead = b.any { (k, n) -> n > (a[k] ?: 0) }
            return when {
                aAhead && bAhead -> ClockOrder.CONCURRENT
                aAhead -> ClockOrder.AFTER
                bAhead -> ClockOrder.BEFORE
                else -> ClockOrder.EQUAL
            }
        }
    }
}

enum class ClockOrder { EQUAL, BEFORE, AFTER, CONCURRENT }
