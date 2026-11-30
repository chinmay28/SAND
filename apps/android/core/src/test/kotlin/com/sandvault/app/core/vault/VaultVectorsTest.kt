package com.sandvault.app.core.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * A whole vault the Go server wrote (vectors/go/vault: six local-folder
 * accounts, files at 2-of-3, 4-of-6 and 3-of-5, a tombstone, empty folders,
 * a sealed settings section) opened, read, edited and recovered from its kit
 * by the phone's code — and, with -Psand.writeVectors, the vaults the phone
 * writes for internal/vault/androidvectors_test.go to read back.
 */
class VaultVectorsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val expect = Vectors.expect()

    private fun engine(base: File, instance: String = expect.instance, file: File = File(base, "vault.sand")) =
        VaultEngine(file, instance, Vectors.stores(base), chunkSize = 4096, backupDelayMs = 0)

    private fun readAll(e: VaultEngine, path: String): ByteArray {
        val entry = e.list(Paths.parent(path)).files.first { it.path == path }
        val out = ByteArrayOutputStream()
        e.download(entry.id, out)
        return out.toByteArray()
    }

    @Test
    fun theGoVaultOpensAndEveryFileReadsBack() {
        val base = Vectors.copyVault(tmp.newFolder("vault"))
        val e = engine(base)
        try {
            e.unlock("not the password")
            fail("a wrong password opened the vault")
        } catch (x: VaultFile.WrongPassword) {
        }
        e.unlock(expect.password)
        assertEquals(6, e.accounts.size)
        for (f in expect.files) {
            val entry = e.list(Paths.parent(f.path)).files.first { it.path == f.path }
            assertEquals(f.scheme, entry.scheme.toString())
            val data = readAll(e, f.path)
            assertEquals(f.path, f.size, data.size.toLong())
            assertEquals(f.path, f.sha256, SandCrypto.sha256(data).toHex())
            f.content?.let { assertArrayEquals(it, data) }
        }
        for (p in expect.absent) assertNull(e.list(Paths.parent(p)).files.firstOrNull { it.path == p })
        for (d in expect.folders) assertTrue(d, e.list(Paths.parent(d)).folders.contains(Paths.base(d)))
        e.close()
    }

    @Test
    fun aFileStillReadsWithAsManyAccountsGoneAsItsCodeTolerates() {
        val base = Vectors.copyVault(tmp.newFolder("vault"))
        // wide.bin is 4-of-6 on all six: lose two accounts' parts.
        File(base, "cloud/a").listFiles()!!.forEach { it.delete() }
        File(base, "cloud/d").deleteRecursively()
        val e = engine(base)
        e.unlock(expect.password)
        val f = expect.files.first { it.path == "/Photos/wide.bin" }
        assertEquals(f.sha256, SandCrypto.sha256(readAll(e, f.path)).toHex())
        e.close()
    }

    @Test
    fun everyAccountsManifestBackupOpensWithThePasswordAlone() {
        val base = Vectors.copyVault(tmp.newFolder("vault"))
        for (dir in File(base, "cloud").listFiles()!!) {
            val snap = ManifestBackup.openWithPassword(File(dir, PartKeys.BACKUP).readBytes(), expect.password)
            assertEquals(expect.files.map { it.path }.sorted(), snap.manifest.entries.map { it.path }.sorted())
            assertEquals(32, snap.dataKey.size)
        }
    }

    @Test
    fun theRecoveryKitImportsOntoAPhoneWithNoVault() {
        val base = Vectors.copyVault(tmp.newFolder("vault"))
        File(base, "vault.sand").delete()
        val kitSand = RecoveryKit.readZip(File(Vectors.root, "kit/kit.zip").readBytes())
        assertEquals(RecoveryKit.SECRET_CODE, RecoveryKit.inspect(kitSand).secret)
        try {
            RecoveryKit.open(kitSand, "0000000000000000000000000")
            fail("a wrong code opened the kit")
        } catch (x: Exception) {
            assertTrue(x is KitCode.Typo || x is RecoveryKit.WrongSecret)
        }
        val kit = RecoveryKit.open(kitSand, expect.kitCode.lowercase())
        val e = engine(base)
        val report = e.importKit(kit, "a new password for the phone")
        assertEquals(expect.files.size, report.files)
        assertTrue(report.accounts.all { it.second == null })
        for (f in expect.files) assertEquals(f.path, f.sha256, SandCrypto.sha256(readAll(e, f.path)).toHex())
        e.close()

        // The recovered vault opens under its new password, and every account now carries its index.
        val again = engine(base)
        again.unlock("a new password for the phone")
        assertEquals(expect.files.size, again.fileCount)
        for (dir in File(base, "cloud").listFiles()!!) {
            ManifestBackup.openWithPassword(File(dir, PartKeys.BACKUP).readBytes(), "a new password for the phone")
        }
        again.close()
    }

    /** The phone's edits to a Go vault: what it adds reads, what it removes is gone, the rest is untouched. */
    @Test
    fun editingTheGoVaultKeepsWhatThePhoneDoesNotKnow() {
        val base = Vectors.copyVault(tmp.newFolder("edited"))
        val before = J.parseObject(File(base, "vault.sand").readBytes())
        val e = engine(base)
        e.unlock(expect.password)
        val phoneFile = "Written on the phone, read on the server.\n".toByteArray()
        e.mkdir("/Phone")
        val up = e.upload("/Phone", bytesSource("from-phone.txt", phoneFile), scheme = Scheme(2, 3))
        assertTrue(up.warnings.toString(), up.warnings.isEmpty())
        val small = e.list("/").files.first { it.name == "small.txt" }
        assertTrue(e.delete(small.id).isEmpty())
        e.close()

        val after = J.parseObject(File(base, "vault.sand").readBytes())
        for (k in listOf("kdf", "check", "data_key", "data_key_id", "settings", "policy")) {
            assertEquals("$k changed", before[k], after[k])
        }
        // A second open sees it all, and the Go vault's own reader is held to the same in TestReadsKotlinVectors.
        val again = engine(base)
        again.unlock(expect.password)
        assertArrayEquals(phoneFile, readAll(again, "/Phone/from-phone.txt"))
        for (f in expect.files.filter { it.path != "/small.txt" }) {
            assertEquals(f.sha256, SandCrypto.sha256(readAll(again, f.path)).toHex())
        }
        again.close()

        Vectors.writeTo?.let { out ->
            val dir = File(out, "edited").also { it.deleteRecursively(); it.mkdirs() }
            base.copyRecursively(File(dir, "vault"))
            Vectors.writeExpect(dir, expect.copy(
                files = expect.files.filter { it.path != "/small.txt" } +
                    Vectors.FileSpec("/Phone/from-phone.txt", phoneFile.size.toLong(), SandCrypto.sha256(phoneFile).toHex(), "2-of-3", null),
                absent = expect.absent + "/small.txt",
                folders = expect.folders + "/Phone",
            ))
        }
    }

    /** A vault the phone makes from nothing, for the Go side to open. */
    @Test
    fun aVaultMadeOnThePhone() {
        val base = tmp.newFolder("fresh")
        File(base, "cloud").mkdirs()
        val password = "made on a phone"
        val e = engine(base, instance = "kotlin-phone")
        e.create(password)
        val ids = ('a'..'f').map { e.addAccount("local", "cloud-$it", mapOf("path" to "cloud/$it")).id }
        e.mkdir("/Photos")
        val files = listOf(
            Triple("/notes.txt", "notes from the phone\n".toByteArray(), Pair(ids.take(3), null as Scheme?)),
            Triple("/Photos/pic.bin", pseudo(1, 12_345), Pair(ids.take(3), null)),
            Triple("/Photos/wide.bin", pseudo(2, 30_000), Pair(ids, null)),
            Triple("/odd.bin", pseudo(3, 8_193), Pair(ids.take(5), Scheme(3, 5))),
            Triple("/empty.bin", ByteArray(0), Pair(emptyList<String>(), null)),
        )
        val specs = files.map { (path, data, spread) ->
            val up = e.upload(Paths.parent(path), bytesSource(Paths.base(path), data), spread.first, spread.second)
            assertTrue(up.warnings.toString(), up.warnings.isEmpty())
            Vectors.FileSpec(path, data.size.toLong(), SandCrypto.sha256(data).toHex(), up.entry.scheme.toString(), null)
        }
        val gone = e.upload("/", bytesSource("gone.txt", "x".toByteArray()), ids.take(3))
        e.delete(gone.entry.id)
        e.mkdir("/Empty/Inside")
        e.close()

        val again = engine(base, instance = "kotlin-phone")
        again.unlock(password)
        for ((path, data, _) in files) assertArrayEquals(path, data, readAll(again, path))
        again.close()
        // Every account got the index, under the vault's own KDF record.
        for (dir in File(base, "cloud").listFiles()!!) {
            val snap = ManifestBackup.openWithPassword(File(dir, PartKeys.BACKUP).readBytes(), password)
            assertEquals(files.size, snap.manifest.entries.size)
        }

        Vectors.writeTo?.let { out ->
            val dir = File(out, "fresh").also { it.deleteRecursively(); it.mkdirs() }
            base.copyRecursively(File(dir, "vault"))
            Vectors.writeExpect(dir, Vectors.Expect(password, "kotlin-phone", specs, listOf("/gone.txt"),
                listOf("/Empty", "/Empty/Inside", "/Photos"), "", ""))
        }
    }

    @Test
    fun aPartFromAnotherFileOrChunkIsNotAccepted() {
        val base = Vectors.copyVault(tmp.newFolder("vault"))
        val e = engine(base)
        e.unlock(expect.password)
        val sea = e.list("/Photos").files.first { it.name == "sea.bin" }
        // Overwrite chunk 0's shards with chunk 1's on two of the three accounts: the race must refuse them.
        for (s in sea.shards.take(2)) {
            val dir = File(base, "cloud").listFiles()!!.first { File(it, s.key).exists() }
            File(dir, PartKeys.chunkShard(sea.archiveId, 1, s.part)).copyTo(File(dir, s.key), overwrite = true)
        }
        try {
            e.download(sea.id, ByteArrayOutputStream())
            fail("a chunk was rebuilt from another chunk's shards")
        } catch (x: VaultEngine.Unreadable) {
        }
        e.close()
    }

    @Test
    fun strictPlacementRefusesTooFewAccounts() {
        val base = Vectors.copyVault(tmp.newFolder("vault"))
        val e = engine(base)
        e.unlock(expect.password)
        val ids = e.accounts.map { it.id }
        try {
            e.upload("/", bytesSource("x", ByteArray(10)), ids.take(1), Scheme(2, 3))
            fail("one account took a 2-of-3 file")
        } catch (x: IllegalArgumentException) {
        }
        val two = e.upload("/", bytesSource("two.bin", ByteArray(100) { it.toByte() }), ids.take(2))
        assertEquals(2, two.entry.redundancy)
        assertFalse(two.warnings.isEmpty())
        assertNotNull(e.entry(two.entry.id))
        e.close()
    }

    private fun bytesSource(name: String, data: ByteArray) = object : VaultEngine.Source {
        override val name = name
        override val size = data.size.toLong()
        override fun open() = data.inputStream()
    }

    private fun pseudo(seed: Long, n: Int): ByteArray {
        val r = java.util.Random(seed)
        return ByteArray(n) { if (r.nextInt(4) == 0) r.nextInt(256).toByte() else "phone "[r.nextInt(6)].code.toByte() }
    }
}
