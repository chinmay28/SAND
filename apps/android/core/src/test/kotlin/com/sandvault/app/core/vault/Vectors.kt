package com.sandvault.app.core.vault

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * Where the cross-implementation vectors live: the committed set under
 * src/test/resources/vectors, or a freshly generated one (`-Psand.vectors=DIR`,
 * which CI uses to hold this side to the Go code as it is today).
 */
object Vectors {
    val root: File = System.getProperty("sand.vectors")?.let(::File) ?: File("src/test/resources/vectors/go")

    /** Set (`-Psand.writeVectors=DIR`) to have the Kotlin tests leave their vaults for the Go test. */
    val writeTo: File? = System.getProperty("sand.writeVectors")?.takeIf { it.isNotBlank() }?.let(::File)

    fun json(name: String): JsonObject = J.parse(File(root, name).readText()).jsonObject

    /** A private copy of a vector vault, so a test can write to it. */
    fun copyVault(into: File): File {
        File(root, "vault").copyRecursively(into, overwrite = true)
        return into
    }

    data class FileSpec(val path: String, val size: Long, val sha256: String, val scheme: String, val content: ByteArray?)

    data class Expect(
        val password: String,
        val instance: String,
        val files: List<FileSpec>,
        val absent: List<String>,
        val folders: List<String>,
        val kitCode: String,
        val movieKey: String,
    )

    fun expect(): Expect {
        val o = json("expect.json")
        return Expect(
            password = o.string("password")!!,
            instance = o.string("instance")!!,
            files = o.array("files")!!.map { f ->
                val m = f.jsonObject
                FileSpec(m.string("path")!!, m.long("size")!!, m.string("sha256")!!, m.string("scheme")!!,
                    m.string("content")?.let { J.unb64.decode(it) })
            },
            absent = o.stringList("absent"),
            folders = o.stringList("folders"),
            kitCode = o.string("kit_code").orEmpty(),
            movieKey = o.string("movie_key").orEmpty(),
        )
    }

    /** Stores whose relative local paths resolve inside [base], as the Go side's did inside its working directory. */
    fun stores(base: File) = Stores(localPath = { p -> File(p).let { if (it.isAbsolute) it else File(base, p) } })

    fun writeExpect(dir: File, e: Expect) {
        val m = linkedMapOf(
            "password" to J.str(e.password),
            "instance" to J.str(e.instance),
            "files" to J.arr(e.files.map { f ->
                JsonObject(linkedMapOf("path" to J.str(f.path), "size" to J.num(f.size), "sha256" to J.str(f.sha256), "scheme" to J.str(f.scheme)))
            }),
            "absent" to J.strings(e.absent),
            "folders" to J.strings(e.folders),
        )
        if (e.movieKey.isNotEmpty()) m["movie_key"] = J.str(e.movieKey)
        File(dir, "expect.json").writeBytes(J.encodePretty(JsonObject(m)))
    }
}
