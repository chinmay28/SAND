package com.sandvault.app.phone

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.sandvault.app.ConfigStore
import com.sandvault.app.core.vault.ObjectInfo
import com.sandvault.app.core.vault.ObjectNotFound
import com.sandvault.app.core.vault.ObjectStore
import com.sandvault.app.core.vault.Stores
import com.sandvault.app.core.vault.VaultEngine
import java.io.File
import java.io.IOException

/**
 * The vault on this phone, for the whole process: one engine, opened on the
 * same file the Go server kept here when "Run on this phone" ran it
 * (files/sand/vault.sand), so a vault made by an earlier version of the app
 * opens as it is — the format is the same, which is what the vectors prove.
 */
object PhoneVault {
    @Volatile private var engine: VaultEngine? = null

    fun dataDir(context: Context) = File(context.filesDir, "sand")
    fun vaultFile(context: Context) = File(dataDir(context), "vault.sand")

    /** Where "a folder on this phone" accounts live: private to the app, gone with it. */
    fun localRoot(context: Context) = File(dataDir(context), "folders")

    fun engine(context: Context): VaultEngine {
        engine?.let { return it }
        synchronized(this) {
            engine?.let { return it }
            val app = context.applicationContext
            val stores = Stores(documentTree = { uri -> DocumentTreeStore(app, Uri.parse(uri)) })
            val e = VaultEngine(vaultFile(app), ConfigStore(app).machineName(), stores)
            engine = e
            return e
        }
    }

    /** The machine name changed: the next open uses the new one. */
    fun reset() {
        synchronized(this) {
            engine?.close()
            engine = null
        }
    }
}

/**
 * A local-folder account in a folder the system picker granted (`content://`
 * tree), the Storage Access Framework counterpart of `LocalFolderStore`: one
 * document per key, directly in the folder.
 */
class DocumentTreeStore(private val context: Context, private val tree: Uri) : ObjectStore {
    private fun root(): DocumentFile =
        DocumentFile.fromTreeUri(context, tree)?.takeIf { it.isDirectory } ?: throw IOException("the folder is no longer available to the app")

    private fun find(key: String): DocumentFile? = root().findFile(key)

    override fun put(key: String, data: ByteArray) {
        val r = root()
        val tmp = r.createFile("application/octet-stream", ".sand-tmp-${System.nanoTime()}") ?: throw IOException("could not write to the folder")
        try {
            context.contentResolver.openOutputStream(tmp.uri, "wt")?.use { it.write(data) } ?: throw IOException("could not write ${tmp.name}")
            r.findFile(key)?.delete()
            if (!tmp.renameTo(key)) throw IOException("could not name $key")
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    override fun get(key: String): ByteArray {
        val f = find(key) ?: throw ObjectNotFound(key)
        return context.contentResolver.openInputStream(f.uri)?.use { it.readBytes() } ?: throw ObjectNotFound(key)
    }

    override fun delete(key: String) {
        find(key)?.let { if (!it.delete()) throw IOException("could not delete $key") }
    }

    override fun list(prefix: String): List<ObjectInfo> =
        root().listFiles().filter { it.isFile && (it.name ?: "").startsWith(prefix) }.map { ObjectInfo(it.name ?: "", it.length()) }

    override fun ping() {
        val r = root()
        if (!r.canWrite()) throw IOException("the app may not write to that folder")
    }
}
