package com.sandvault.app.phone

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sandvault.app.core.vault.Entry
import com.sandvault.app.core.vault.RecoveryKit
import com.sandvault.app.core.vault.Scheme
import com.sandvault.app.core.vault.VaultEngine
import com.sandvault.app.core.vault.VaultFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.time.Instant

/**
 * What the native screens show, for the life of the process (so turning the
 * phone does not lose the folder or a transfer). Every engine call runs off
 * the main thread; the screens only read this state and call these actions.
 */
class PhoneModel(private val app: Context) {
    val engine: VaultEngine get() = PhoneVault.engine(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var unlocked by mutableStateOf(false)
        private set
    var dir by mutableStateOf("/")
        private set
    var listing by mutableStateOf<VaultEngine.Listing?>(null)
        private set
    var accounts by mutableStateOf<List<VaultEngine.AccountState>>(emptyList())
        private set
    var busy by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    var problem by mutableStateOf<String?>(null)
    val transfers = mutableStateListOf<Transfer>()

    /** Set when the vault file is one this app cannot open, with what to do about it. */
    var unreadable by mutableStateOf<String?>(null)
        private set

    class Transfer(val id: Long, val name: String, val upload: Boolean) {
        var done by mutableStateOf(0L)
        var total by mutableStateOf(0L)
    }

    val vaultExists: Boolean get() = PhoneVault.vaultFile(app).isFile

    /** Reads the vault file's clear part, so the lock screen can say if it cannot be opened at all. */
    fun inspect() {
        unreadable = null
        if (!vaultExists) return
        unreadable = try {
            VaultFile(PhoneVault.vaultFile(app)).read()
            null
        } catch (e: VaultFile.Unsupported) {
            "${e.message}. It was written by a newer SAND. Install that version of the app, export a recovery kit from it, and import the kit here."
        } catch (e: Exception) {
            "The vault file on this phone cannot be read (${e.message}). If an earlier version of the app ran it, export a recovery kit from a server that shares the vault and import it here."
        }
    }

    private fun run(label: String?, block: suspend () -> Unit) {
        scope.launch {
            busy = label
            try {
                block()
            } catch (e: Exception) {
                problem = when (e) {
                    is VaultFile.WrongPassword -> "Wrong password."
                    else -> e.message ?: e.toString()
                }
            } finally {
                busy = null
            }
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    fun create(password: String) = run("Creating the vault…") {
        io { engine.create(password) }
        afterUnlock()
    }

    fun unlock(password: String) = run("Unlocking…") {
        io { engine.unlock(password) }
        afterUnlock()
    }

    fun importKit(bytes: ByteArray, secret: String, password: String, replace: Boolean) = run("Opening the kit… (this takes a few seconds)") {
        val report = io {
            val kitSand = RecoveryKit.readZip(bytes)
            val kit = RecoveryKit.open(kitSand, secret)
            engine.importKit(kit, password, replace)
        }
        afterUnlock()
        val down = report.accounts.filter { it.second != null }
        message = buildString {
            append("Recovered ${report.files} file(s); the index came from ${report.indexFrom}.")
            if (down.isNotEmpty()) append(" Not reachable from here: " + down.joinToString { "${it.first.name} (${it.second})" } + ".")
            if (report.passwordChanged) append(" The vault password changed after this kit was made, so the kit's own index was used.")
        }
    }

    private suspend fun afterUnlock() {
        unlocked = true
        dir = "/"
        refresh()
        scope.launch {
            val r = runCatching { io { engine.pull() } }.getOrNull()
            if (r?.adopted == true) refresh()
        }
    }

    fun lock() {
        engine.lock()
        unlocked = false
        listing = null
        accounts = emptyList()
    }

    suspend fun refresh() {
        if (!engine.unlocked) { unlocked = false; return }
        val d = dir
        listing = io { engine.list(d) }
        accounts = io { engine.accountStates() }
    }

    fun refreshNow() = run(null) { refresh() }

    fun open(folder: String) {
        dir = folder
        run(null) { refresh() }
    }

    fun mkdir(name: String) = run(null) {
        io { engine.mkdir(com.sandvault.app.core.vault.Paths.join(dir, com.sandvault.app.core.vault.Paths.sanitizeName(name))) }
        refresh()
    }

    fun rename(e: Entry, name: String) = run(null) {
        io { engine.rename(e.id, name) }
        refresh()
    }

    fun delete(e: Entry) = run("Deleting ${e.name}…") {
        val warnings = io { engine.delete(e.id) }
        refresh()
        message = if (warnings.isEmpty()) "Deleted ${e.name}." else "Deleted ${e.name}. " + warnings.joinToString("; ")
    }

    fun removeFolder(path: String) = run(null) {
        io { engine.removeFolder(path) }
        refresh()
    }

    fun syncIndex() = run("Checking the other machines' index…") {
        val r = io { engine.pull() }
        refresh()
        val b = io { engine.pushBackup() }
        message = buildString {
            append(if (r.adopted) "Took the newer index another machine wrote." else "This phone's index is current.")
            if (r.diverged.isNotEmpty()) append(" The copies on ${r.diverged.joinToString()} have changes this phone has not seen and this one has changes they have not; a SAND server that shares the vault merges them.")
            append(" Index written to ${b.written} account(s).")
            (r.warnings + b.warnings).takeIf { it.isNotEmpty() }?.let { append(" " + it.joinToString("; ")) }
        }
    }

    private var transferIds = 0L

    /** Uploads picked files into the current folder, one after another. */
    fun upload(uris: List<Uri>, accountIds: List<String>, scheme: Scheme?) {
        val target = dir
        scope.launch {
            for (uri in uris) {
                val name = displayName(uri) ?: "file"
                val size = sizeOf(uri)
                val t = Transfer(++transferIds, name, upload = true).also { it.total = size; transfers += it }
                try {
                    val r = io {
                        engine.upload(target, object : VaultEngine.Source {
                            override val name = name
                            override val size = size
                            override fun open(): InputStream = app.contentResolver.openInputStream(uri) ?: throw java.io.IOException("cannot read $name")
                            override val modifiedAt: Instant? = null
                        }, accountIds, scheme, VaultEngine.Progress { done, _ -> scope.launch { t.done = done } })
                    }
                    message = if (r.warnings.isEmpty()) "Stored ${r.entry.name} (${r.entry.scheme})." else "Stored ${r.entry.name}. " + r.warnings.joinToString("; ")
                } catch (e: Exception) {
                    problem = "${name}: ${e.message}"
                } finally {
                    transfers.remove(t)
                }
                runCatching { refresh() }
            }
        }
    }

    /** Rebuilds a file into a private temporary, then hands it on; the temporary goes on failure. */
    fun fetch(e: Entry, then: suspend (File) -> Unit) {
        scope.launch {
            val t = Transfer(++transferIds, e.name, upload = false).also { it.total = e.size; transfers += it }
            val tmp = File(File(app.cacheDir, "rebuilt").apply { mkdirs() }, "${System.nanoTime()}-${e.id}")
            try {
                io { tmp.outputStream().use { out -> engine.download(e.id, out, VaultEngine.Progress { done, _ -> scope.launch { t.done = done } }) } }
                then(tmp)
            } catch (x: Exception) {
                problem = "${e.name}: ${x.message}"
            } finally {
                transfers.remove(t)
                tmp.delete()
            }
        }
    }

    fun addAccount(kind: String, name: String, options: Map<String, String>, done: () -> Unit) = run("Connecting ${name.ifBlank { kind }}…") {
        io { engine.addAccount(kind, name, options) }
        refresh()
        done()
    }

    fun removeAccount(id: String) = run(null) {
        io { engine.removeAccount(id) }
        refresh()
    }

    private fun displayName(uri: Uri): String? = runCatching {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun sizeOf(uri: Uri): Long {
        val known = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        }.getOrNull()
        if (known != null && known >= 0) return known
        var n = 0L
        app.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) { val r = input.read(buf); if (r < 0) break; n += r }
        }
        return n
    }

    companion object {
        @Volatile private var instance: PhoneModel? = null
        fun get(context: Context): PhoneModel = instance ?: synchronized(this) {
            instance ?: PhoneModel(context.applicationContext).also { instance = it }
        }
    }
}
