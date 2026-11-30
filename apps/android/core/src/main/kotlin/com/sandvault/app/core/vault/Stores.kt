package com.sandvault.app.core.vault

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What the vault asks of an account (`provider.Provider`): flat object keys, whole objects. */
interface ObjectStore {
    fun put(key: String, data: ByteArray)

    /** Throws [ObjectNotFound] when the account does not hold [key]. */
    fun get(key: String): ByteArray

    /** Deleting what is not there is not an error. */
    fun delete(key: String)

    fun list(prefix: String = ""): List<ObjectInfo>

    /** Throws if the account cannot be reached or refuses the credentials. */
    fun ping()
}

data class ObjectInfo(val key: String, val size: Long)

class ObjectNotFound(key: String) : Exception("object not found: $key")

/** An account the phone app cannot reach, with the reason to show. */
class StoreUnavailable(message: String) : Exception(message)

/** `provider.ValidateKey`. */
internal fun validateKey(key: String) {
    require(key.isNotEmpty()) { "object key is empty" }
    require(key != "." && key != "..") { "object key \"$key\" names a folder, not an object" }
    require(!key.contains('/') && !key.contains('\\')) { "object key \"$key\" contains a path separator" }
}

/**
 * Builds the store for an account config, with the Go backends' defaults
 * (`provider.WithDefaults`) applied the same way: a blank option takes its
 * default, so a WebDAV or Dropbox account always has a folder.
 */
class Stores(
    private val http: OkHttpClient = defaultClient(),
    /** The app's way to a folder the system file picker granted (`content://` paths). */
    private val documentTree: ((String) -> ObjectStore)? = null,
    /** Where a local folder's path points; relative paths resolve against the process's directory, as Go's do. */
    private val localPath: (String) -> File = { File(it) },
) {
    /** Kinds the phone app connects and reads. */
    val supported = setOf("local", "webdav", "s3", "dropbox", "gdrive")

    /**
     * The store, or [StoreUnavailable] naming why not. [onCredentials] is told
     * when a backend rotates a credential (a new refresh token), so the vault
     * can store it.
     */
    fun open(cfg: AccountConfig, instance: String, onCredentials: (Map<String, String>) -> Unit = {}): ObjectStore {
        if (cfg.livesElsewhere(instance)) throw StoreUnavailable("lives on ${cfg.host}; its parts are read there")
        val o = withDefaults(cfg.kind, cfg.options)
        return when (cfg.kind) {
            "local" -> {
                val path = o["path"].orEmpty().trim()
                if (path.isEmpty()) throw StoreUnavailable("${cfg.name} has no folder")
                if (path.startsWith("content://")) {
                    documentTree?.invoke(path) ?: throw StoreUnavailable("a picked folder needs the app")
                } else {
                    LocalFolderStore(localPath(path))
                }
            }
            "webdav" -> WebDavStore(http, o["url"].orEmpty(), o["username"].orEmpty(), o["password"].orEmpty(), o["prefix"].orEmpty())
            "s3" -> S3Store(http, o)
            "dropbox" -> DropboxStore(http, o, onCredentials)
            "gdrive" -> GDriveStore(http, o, onCredentials)
            else -> throw StoreUnavailable(
                if (cfg.local) "a ${label(cfg.kind)} folder lives on the computer that syncs it" else "${label(cfg.kind)} is not in the phone app yet")
        }
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .writeTimeout(5, TimeUnit.MINUTES)
            .build()

        private val DEFAULTS = mapOf(
            "webdav" to mapOf("prefix" to "sand"),
            "dropbox" to mapOf("prefix" to "sand"),
            "s3" to mapOf("region" to "us-east-1"),
        )

        fun withDefaults(kind: String, options: Map<String, String>): Map<String, String> {
            val out = LinkedHashMap(options)
            for ((k, v) in DEFAULTS[kind] ?: emptyMap()) if (out[k].isNullOrEmpty()) out[k] = v
            return out
        }

        fun label(kind: String): String = when (kind) {
            "local" -> "Local folder"
            "webdav" -> "WebDAV / Nextcloud"
            "s3" -> "S3-compatible storage"
            "dropbox" -> "Dropbox"
            "gdrive" -> "Google Drive"
            "onedrive" -> "OneDrive"
            "box" -> "Box"
            "sftp" -> "SFTP"
            "proton", "protoncli", "protonapp" -> "Proton Drive"
            "icloud" -> "iCloud Drive"
            "mega" -> "MEGA"
            "jottacloud" -> "Jottacloud"
            "synccom" -> "Sync.com"
            "tresorit" -> "Tresorit"
            "icedrive" -> "Icedrive"
            "drime" -> "Drime"
            "filen" -> "Filen"
            "internxt" -> "Internxt"
            "zoho" -> "Zoho WorkDrive"
            else -> kind
        }
    }
}

// ---------------------------------------------------------------- local

/** `provider/local.go`: one file per key, directly in the folder, written through a temporary and renamed. */
class LocalFolderStore(root: File) : ObjectStore {
    private val root = root.absoluteFile

    private fun resolve(key: String): File {
        validateKey(key)
        return File(root, key)
    }

    private fun checkRoot() {
        if (!root.isDirectory) throw java.io.IOException("cannot use ${root.path}: it is not a folder")
    }

    override fun put(key: String, data: ByteArray) {
        val f = resolve(key)
        checkRoot()
        val tmp = File.createTempFile(".sand-tmp-", "", root)
        try {
            java.io.FileOutputStream(tmp).use { it.write(data); it.fd.sync() }
            if (!tmp.renameTo(f)) throw java.io.IOException("finalizing shard ${f.name} failed")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override fun get(key: String): ByteArray {
        val f = resolve(key)
        if (!f.isFile) throw ObjectNotFound(key)
        return f.readBytes()
    }

    override fun delete(key: String) {
        val f = resolve(key)
        if (f.exists() && !f.delete()) throw java.io.IOException("could not delete ${f.name}")
        if (!f.exists()) checkRoot()
    }

    override fun list(prefix: String): List<ObjectInfo> {
        checkRoot()
        val out = ArrayList<ObjectInfo>()
        root.walkTopDown().filter { it.isFile }.forEach { f ->
            val key = f.relativeTo(root).invariantSeparatorsPath
            if (key.startsWith(prefix)) out += ObjectInfo(key, f.length())
        }
        return out
    }

    override fun ping() {
        val parent = root.parentFile
        if (parent == null || !parent.isDirectory) throw java.io.IOException("cannot use ${root.path}: its parent folder is not there")
        if (!root.isDirectory && !root.mkdir()) throw java.io.IOException("cannot create ${root.path}")
        val probe = File(root, ".sand-write-probe")
        probe.writeText("ok")
        probe.delete()
    }
}

// ---------------------------------------------------------------- HTTP helpers

internal fun Response.failure(op: String): Exception {
    val body = runCatching { body?.string().orEmpty() }.getOrDefault("").trim().replace(Regex("\\s+"), " ").take(300)
    val text = if (body.isEmpty()) "$op: HTTP $code" else "$op: HTTP $code: $body"
    return java.io.IOException(text)
}

internal fun Response.bytes(): ByteArray = body?.bytes() ?: ByteArray(0)

private val OCTET = "application/octet-stream".toMediaType()
private val JSON_TYPE = "application/json".toMediaType()

private fun formEncode(vararg pairs: Pair<String, String>): String =
    pairs.joinToString("&") { (k, v) -> URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8") }

// ---------------------------------------------------------------- WebDAV

/** `provider/webdav.go`: objects at <url>/<prefix>/<key>, Basic auth, PROPFIND Depth: infinity to list. */
class WebDavStore(
    private val http: OkHttpClient,
    url: String,
    private val username: String,
    private val password: String,
    prefix: String,
) : ObjectStore {
    private val root: URI
    private val prefix = normalizePrefix(prefix)

    init {
        var raw = url.trim()
        if (!raw.contains("://")) raw = "https://$raw"
        val u = URI(raw)
        require(!u.host.isNullOrEmpty()) { "invalid WebDAV URL \"$raw\"" }
        root = URI(u.scheme, u.userInfo, u.host, u.port, "/" + (u.path ?: "").trim('/'), null, null)
    }

    private fun at(path: String): String = URI(root.scheme, root.userInfo, root.host, root.port, path, null, null).toASCIIString()

    private fun objectUrl(key: String) = at(root.path.trimEnd('/') + "/" + prefix + key)

    private fun req(method: String, url: String, body: ByteArray? = null, headers: Map<String, String> = emptyMap()): Response {
        val b = Request.Builder().url(url)
            .header("Authorization", okhttp3.Credentials.basic(username, password, Charsets.UTF_8))
        for ((k, v) in headers) b.header(k, v)
        val rb = when {
            body != null -> body.toRequestBody(if (headers["Content-Type"] != null) headers.getValue("Content-Type").toMediaType() else OCTET)
            method == "PUT" || method == "MKCOL" || method == "PROPFIND" -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        b.method(method, rb)
        return http.newCall(b.build()).execute()
    }

    private fun mkcolAll(key: String) {
        val dir = (prefix + key).substringBeforeLast('/', "")
        if (dir.isEmpty()) return
        var built = root.path.trimEnd('/')
        for (segment in dir.split('/')) {
            if (segment.isEmpty()) continue
            built += "/$segment"
            req("MKCOL", at(built)).use { r ->
                if (!r.isSuccessful && r.code != 405 && r.code != 409) throw r.failure("webdav mkcol $built")
            }
        }
    }

    override fun put(key: String, data: ByteArray) {
        validateKey(key)
        mkcolAll(key)
        req("PUT", objectUrl(key), data).use { if (!it.isSuccessful) throw it.failure("webdav put") }
    }

    override fun get(key: String): ByteArray {
        validateKey(key)
        req("GET", objectUrl(key)).use { r ->
            if (r.code == 404) throw ObjectNotFound(key)
            if (!r.isSuccessful) throw r.failure("webdav get")
            return r.bytes()
        }
    }

    override fun delete(key: String) {
        validateKey(key)
        req("DELETE", objectUrl(key)).use { r ->
            if (r.code == 404) return
            if (!r.isSuccessful) throw r.failure("webdav delete")
        }
    }

    override fun list(prefix: String): List<ObjectInfo> {
        val body = """<?xml version="1.0"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:getcontentlength/><d:resourcetype/></d:prop></d:propfind>""".toByteArray()
        val configured = root.path.trimEnd('/') + "/" + this.prefix
        val text = req("PROPFIND", at(configured), body, mapOf("Depth" to "infinity", "Content-Type" to "application/xml")).use { r ->
            if (r.code == 404) return emptyList()
            if (!r.isSuccessful) throw r.failure("webdav propfind")
            r.body?.string().orEmpty()
        }
        val responses = Dav.parse(text)
        val base = Dav.listedBase(responses, configured)
        val out = ArrayList<ObjectInfo>()
        for (r in responses) {
            if (!r.found || r.collection) continue
            val path = Dav.path(r.href)
            val key = when {
                path.regionMatches(0, base, 0, base.length, ignoreCase = true) -> path.substring(base.length)
                path.regionMatches(0, configured, 0, configured.length, ignoreCase = true) -> path.substring(configured.length)
                else -> throw java.io.IOException("webdav propfind: $path is not under $base")
            }
            if (key.isEmpty() || !key.startsWith(prefix)) continue
            out += ObjectInfo(key, r.length)
        }
        return out
    }

    override fun ping() {
        req("PROPFIND", root.toASCIIString(), headers = mapOf("Depth" to "0")).use { r ->
            if (r.code == 401) throw java.io.IOException("webdav: credentials rejected")
            if (!r.isSuccessful) throw r.failure("webdav check")
        }
    }
}

/** The bits of a PROPFIND multistatus the store reads (`davResponse`). */
internal object Dav {
    class Item(val href: String, val found: Boolean, val collection: Boolean, val length: Long)

    fun parse(xml: String): List<Item> {
        val f = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        val doc = f.newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(xml)))
        val out = ArrayList<Item>()
        val responses = doc.getElementsByTagNameNS("*", "response")
        for (i in 0 until responses.length) {
            val r = responses.item(i) as org.w3c.dom.Element
            val href = r.getElementsByTagNameNS("*", "href").item(0)?.textContent?.trim().orEmpty()
            val stats = r.getElementsByTagNameNS("*", "propstat")
            var chosen: org.w3c.dom.Element? = null
            for (j in 0 until stats.length) {
                val ps = stats.item(j) as org.w3c.dom.Element
                val status = ps.getElementsByTagNameNS("*", "status").item(0)?.textContent.orEmpty()
                if (" $status ".contains(" 200 ")) { chosen = ps; break }
            }
            if (chosen == null) {
                for (j in 0 until stats.length) {
                    val ps = stats.item(j) as org.w3c.dom.Element
                    if (ps.getElementsByTagNameNS("*", "status").item(0)?.textContent.isNullOrBlank()) { chosen = ps; break }
                }
            }
            if (chosen == null) { out += Item(href, false, false, 0); continue }
            val collection = chosen.getElementsByTagNameNS("*", "collection").length > 0
            val len = chosen.getElementsByTagNameNS("*", "getcontentlength").item(0)?.textContent?.trim()?.toLongOrNull() ?: 0
            out += Item(href, true, collection, len)
        }
        return out
    }

    fun path(href: String): String {
        val h = href.trim()
        if (h.contains("://")) runCatching { return URI(h).rawPath.let { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") } }
        return runCatching { java.net.URLDecoder.decode(h.replace("+", "%2B"), "UTF-8") }.getOrDefault(h)
    }

    fun listedBase(items: List<Item>, configured: String): String {
        var best = ""
        for (r in items) {
            if (!r.found || !r.collection) continue
            var p = path(r.href)
            if (!p.endsWith("/")) p += "/"
            if (best.isEmpty() || p.length < best.length) best = p
        }
        fun last(s: String) = s.trimEnd('/').substringAfterLast('/')
        return if (best.isEmpty() || !last(best).equals(last(configured), ignoreCase = true)) configured else best
    }
}

/** `normalizePrefix`: "sand" → "sand/", "" → "". */
internal fun normalizePrefix(p: String): String {
    val t = p.trim().trim('/')
    return if (t.isEmpty()) "" else "$t/"
}

// ---------------------------------------------------------------- S3

/** `provider/s3.go`: Signature V4, path-style on a custom endpoint, virtual-hosted on Amazon. */
class S3Store(private val http: OkHttpClient, o: Map<String, String>) : ObjectStore {
    private val bucket = o["bucket"].orEmpty()
    private val region = o["region"].orEmpty()
    private val accessKey = o["access_key_id"].orEmpty()
    private val secretKey = o["secret_access_key"].orEmpty()
    private val prefix = normalizePrefix(o["prefix"].orEmpty())
    private val scheme: String
    private val host: String
    private val pathStyle: Boolean

    init {
        val raw = o["endpoint"].orEmpty().trim()
        if (raw.isEmpty()) {
            scheme = "https"; host = "s3.$region.amazonaws.com"; var ps = false
            o["path_style"]?.trim()?.takeIf { it.isNotEmpty() }?.let { ps = it == "true" || it == "1" || it == "yes" }
            pathStyle = ps
        } else {
            val u = URI(if (raw.contains("://")) raw else "https://$raw")
            require(!u.host.isNullOrEmpty()) { "invalid endpoint URL \"$raw\"" }
            scheme = u.scheme
            val defaultPort = if (u.scheme == "http") 80 else 443
            host = if (u.port > 0 && u.port != defaultPort) "${u.host}:${u.port}" else u.host
            var ps = true
            o["path_style"]?.trim()?.takeIf { it.isNotEmpty() }?.let { ps = it == "true" || it == "1" || it == "yes" }
            pathStyle = ps
        }
    }

    private fun objectTarget(key: String): Pair<String, String> =
        if (pathStyle) host to "/$bucket/$prefix$key" else "$bucket.$host" to "/$prefix$key"

    private fun bucketTarget(): Pair<String, String> = if (pathStyle) host to "/$bucket" else "$bucket.$host" to "/"

    private fun call(method: String, target: Pair<String, String>, query: Map<String, String> = emptyMap(), body: ByteArray? = null): Response {
        val (h, path) = target
        val payload = body ?: ByteArray(0)
        val now = ZonedDateTime.now(ZoneOffset.UTC)
        val amzDate = now.format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT))
        val dateStamp = now.format(DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT))
        val payloadHash = SandCrypto.sha256(payload).toHex()
        val canonicalUri = SigV4.canonicalUri(path)
        val canonicalQuery = SigV4.canonicalQuery(query)
        val headers = sortedMapOf("host" to h, "x-amz-content-sha256" to payloadHash, "x-amz-date" to amzDate)
        val canonicalHeaders = headers.entries.joinToString("") { "${it.key}:${it.value}\n" }
        val signed = headers.keys.joinToString(";")
        val canonicalRequest = listOf(method, canonicalUri, canonicalQuery, canonicalHeaders, signed, payloadHash).joinToString("\n")
        val scope = "$dateStamp/$region/s3/aws4_request"
        val toSign = listOf("AWS4-HMAC-SHA256", amzDate, scope, SandCrypto.sha256(canonicalRequest.toByteArray()).toHex()).joinToString("\n")
        var k = SigV4.hmac("AWS4$secretKey".toByteArray(), dateStamp)
        k = SigV4.hmac(k, region); k = SigV4.hmac(k, "s3"); k = SigV4.hmac(k, "aws4_request")
        val signature = SigV4.hmac(k, toSign).toHex()
        val url = "$scheme://$h$canonicalUri" + (if (canonicalQuery.isEmpty()) "" else "?$canonicalQuery")
        val rb = when (method) {
            "PUT", "POST" -> payload.toRequestBody(OCTET)
            else -> null
        }
        val req = Request.Builder().url(url).method(method, rb)
            .header("X-Amz-Date", amzDate)
            .header("X-Amz-Content-Sha256", payloadHash)
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=$accessKey/$scope, SignedHeaders=$signed, Signature=$signature")
            .build()
        return http.newCall(req).execute()
    }

    private fun errorCode(text: String): String = Regex("<Code>([^<]*)</Code>").find(text)?.groupValues?.get(1).orEmpty()

    override fun put(key: String, data: ByteArray) {
        call("PUT", objectTarget(key), body = data).use { if (!it.isSuccessful) throw it.failure("s3 put") }
    }

    override fun get(key: String): ByteArray = call("GET", objectTarget(key)).use { r ->
        if (r.code == 404) {
            val text = r.body?.string().orEmpty()
            if (errorCode(text) == "NoSuchKey") throw ObjectNotFound(key)
            throw java.io.IOException("s3 get: HTTP 404: ${errorCode(text)}")
        }
        if (!r.isSuccessful) throw r.failure("s3 get")
        r.bytes()
    }

    override fun delete(key: String) {
        call("DELETE", objectTarget(key)).use { r ->
            if (r.code == 404 && errorCode(r.body?.string().orEmpty()) == "NoSuchKey") return
            if (!r.isSuccessful) throw r.failure("s3 delete")
        }
    }

    override fun list(prefix: String): List<ObjectInfo> {
        val out = ArrayList<ObjectInfo>()
        var token = ""
        while (true) {
            val q = linkedMapOf("list-type" to "2", "prefix" to this.prefix + prefix)
            if (token.isNotEmpty()) q["continuation-token"] = token
            val text = call("GET", bucketTarget(), q).use { r ->
                if (!r.isSuccessful) throw r.failure("s3 list")
                r.body?.string().orEmpty()
            }
            val f = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            val doc = f.newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(text)))
            val contents = doc.getElementsByTagName("Contents")
            for (i in 0 until contents.length) {
                val c = contents.item(i) as org.w3c.dom.Element
                val k = c.getElementsByTagName("Key").item(0)?.textContent.orEmpty()
                val s = c.getElementsByTagName("Size").item(0)?.textContent?.trim()?.toLongOrNull() ?: 0
                out += ObjectInfo(k.removePrefix(this.prefix), s)
            }
            val truncated = doc.getElementsByTagName("IsTruncated").item(0)?.textContent?.trim() == "true"
            token = doc.getElementsByTagName("NextContinuationToken").item(0)?.textContent.orEmpty()
            if (!truncated || token.isEmpty()) return out
        }
    }

    override fun ping() {
        call("GET", bucketTarget(), linkedMapOf("list-type" to "2", "max-keys" to "1")).use { r ->
            if (!r.isSuccessful) {
                val text = r.body?.string().orEmpty()
                if (errorCode(text) == "NoSuchBucket") throw java.io.IOException("s3 bucket check: bucket \"$bucket\" does not exist at $host")
                throw java.io.IOException("s3 bucket check: HTTP ${r.code}: ${errorCode(text)}")
            }
        }
    }
}

internal object SigV4 {
    fun hmac(key: ByteArray, data: String): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data.toByteArray())
    }

    /** `uriEncode`: unreserved bytes as they are, everything else %XX, '/' kept in a path. */
    fun encode(s: String, encodeSlash: Boolean): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~' -> sb.append(ch)
                ch == '/' && !encodeSlash -> sb.append(ch)
                else -> sb.append(String.format(Locale.ROOT, "%%%02X", c))
            }
        }
        return sb.toString()
    }

    fun canonicalUri(path: String): String {
        if (path.isEmpty()) return "/"
        val joined = path.split("/").joinToString("/") { encode(it, false) }
        return if (joined.startsWith("/")) joined else "/$joined"
    }

    fun canonicalQuery(q: Map<String, String>): String =
        q.entries.sortedBy { it.key }.joinToString("&") { encode(it.key, true) + "=" + encode(it.value, true) }
}

// ---------------------------------------------------------------- OAuth

/** `tokenSource`: an access token from a refresh token, refreshed a minute before it expires. */
class TokenSource(
    private val http: OkHttpClient,
    private val tokenUrl: String,
    private val clientId: String,
    private val clientSecret: String,
    private var refreshToken: String,
    private val staticToken: String = "",
    private val onRotate: (String) -> Unit = {},
) {
    private var token = ""
    private var expiresAt = 0L

    @Synchronized
    fun accessToken(): String {
        if (staticToken.isNotEmpty() && refreshToken.isEmpty()) return staticToken
        if (token.isNotEmpty() && System.currentTimeMillis() < expiresAt - 60_000) return token
        val form = mutableListOf("grant_type" to "refresh_token", "refresh_token" to refreshToken, "client_id" to clientId)
        if (clientSecret.isNotEmpty()) form += "client_secret" to clientSecret
        val tok = OAuth.postToken(http, tokenUrl, form)
        token = tok.access
        expiresAt = System.currentTimeMillis() + (if (tok.expiresIn > 0) tok.expiresIn * 1000 else 3_600_000)
        if (tok.refresh.isNotEmpty() && tok.refresh != refreshToken) {
            refreshToken = tok.refresh
            onRotate(tok.refresh)
        }
        return token
    }

    @Synchronized
    fun invalidate() { token = "" }
}

object OAuth {
    data class Tokens(val access: String, val refresh: String, val expiresIn: Long)

    fun postToken(http: OkHttpClient, url: String, form: List<Pair<String, String>>): Tokens {
        val req = Request.Builder().url(url)
            .header("Accept", "application/json")
            .post(formEncode(*form.toTypedArray()).toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw r.failure("token exchange")
            val o = J.parse(r.body?.string().orEmpty()).jsonObject
            val access = o.string("access_token").orEmpty()
            if (access.isEmpty()) throw java.io.IOException("${URI(url).host} returned no access token")
            return Tokens(access, o.string("refresh_token").orEmpty(), o.long("expires_in") ?: 0)
        }
    }

    /** The two sign-ins the phone offers, with the server's endpoints and parameters (`OAuthSpec`). */
    data class Spec(
        val kind: String,
        val authUrl: String,
        val tokenUrl: String,
        val scopes: List<String>,
        val params: Map<String, String>,
        val pkce: Boolean,
        val clientIdField: String,
        val clientSecretField: String,
    )

    val DROPBOX = Spec("dropbox", "https://www.dropbox.com/oauth2/authorize", "https://api.dropbox.com/oauth2/token",
        emptyList(), mapOf("token_access_type" to "offline"), pkce = false, clientIdField = "app_key", clientSecretField = "app_secret")

    val GOOGLE = Spec("gdrive", "https://accounts.google.com/o/oauth2/v2/auth", "https://oauth2.googleapis.com/token",
        listOf("https://www.googleapis.com/auth/drive.file"), mapOf("access_type" to "offline", "prompt" to "consent"),
        pkce = true, clientIdField = "client_id", clientSecretField = "client_secret")

    fun spec(kind: String): Spec? = when (kind) { "dropbox" -> DROPBOX; "gdrive" -> GOOGLE; else -> null }

    /**
     * The redirect a phone sign-in comes back to. The same address the vault
     * on the phone used when it was the Go server, so an OAuth app already
     * registered for it keeps working; the app listens there only while a
     * sign-in is open.
     */
    const val REDIRECT_PORT = 8123
    const val REDIRECT_PATH = "/api/providers/oauth/callback"
    const val REDIRECT_URI = "http://127.0.0.1:$REDIRECT_PORT$REDIRECT_PATH"

    /** `AuthCodeURL`. */
    fun authUrl(spec: Spec, clientId: String, redirectUri: String, state: String, challenge: String?): String {
        val p = linkedMapOf("response_type" to "code", "client_id" to clientId, "redirect_uri" to redirectUri, "state" to state)
        if (spec.scopes.isNotEmpty()) p["scope"] = spec.scopes.joinToString(" ")
        p.putAll(spec.params)
        if (spec.pkce && challenge != null) { p["code_challenge"] = challenge; p["code_challenge_method"] = "S256" }
        return spec.authUrl + "?" + formEncode(*p.toList().toTypedArray())
    }

    /** `NewPKCE`. */
    fun pkce(): Pair<String, String> {
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        val verifier = enc.encodeToString(SandCrypto.randomBytes(32))
        return verifier to enc.encodeToString(SandCrypto.sha256(verifier.toByteArray()))
    }

    /** `Exchange`: a refresh token is required, as the server requires one. */
    fun exchange(http: OkHttpClient, spec: Spec, clientId: String, clientSecret: String, code: String, redirectUri: String, verifier: String?): Tokens {
        val form = mutableListOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirectUri, "client_id" to clientId)
        if (clientSecret.isNotEmpty()) form += "client_secret" to clientSecret
        if (!verifier.isNullOrEmpty()) form += "code_verifier" to verifier
        val tok = postToken(http, spec.tokenUrl, form)
        if (tok.refresh.isEmpty()) {
            throw java.io.IOException("${URI(spec.tokenUrl).host} returned no refresh token — if you have connected this app to the account before, revoke it in the account's security settings and sign in again")
        }
        return tok
    }

    /** The account options a sign-in stores (`OAuthSpec.Options`). */
    fun options(spec: Spec, clientId: String, clientSecret: String, tok: Tokens): Map<String, String> {
        val out = linkedMapOf(spec.clientIdField to clientId, "refresh_token" to tok.refresh)
        if (clientSecret.isNotEmpty()) out[spec.clientSecretField] = clientSecret
        return out
    }
}

// ---------------------------------------------------------------- Dropbox

/** `provider/dropbox.go`: files at /<prefix>/<key>, overwrite mode, recursive list_folder. */
class DropboxStore(private val http: OkHttpClient, o: Map<String, String>, onCredentials: (Map<String, String>) -> Unit) : ObjectStore {
    private val prefix = o["prefix"].orEmpty().trim().trim('/')
    private val tokens: TokenSource

    init {
        if (o["access_token"].isNullOrBlank() && o["refresh_token"].isNullOrBlank()) {
            throw StoreUnavailable("dropbox: provide either a refresh token or an access token")
        }
        tokens = TokenSource(http, OAuth.DROPBOX.tokenUrl, o["app_key"].orEmpty(), o["app_secret"].orEmpty(),
            o["refresh_token"].orEmpty().trim(), o["access_token"].orEmpty().trim()) { onCredentials(mapOf("refresh_token" to it)) }
    }

    private fun remotePath(key: String): String = "/" + listOfNotNull(prefix.takeIf { it.isNotEmpty() }, key.trim('/')).joinToString("/")

    private fun arg(m: Map<String, Any>): String = J.codec.encodeToString(JsonElement.serializer(), JsonObject(m.mapValues { (_, v) ->
        when (v) { is Boolean -> J.bool(v); else -> J.str(v.toString()) }
    })).let { s ->
        // HTTP headers carry ASCII: non-ASCII becomes \uXXXX, as Dropbox asks.
        buildString { for (c in s) if (c.code < 128) append(c) else append(String.format(Locale.ROOT, "\\u%04x", c.code)) }
    }

    private fun tags(body: String): List<String> {
        val o = runCatching { J.parse(body).jsonObject }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        var node: JsonElement? = o["error"]
        while (node is JsonObject) {
            val tag = node.string(".tag") ?: break
            out += tag
            node = node[tag]
        }
        if (out.isEmpty()) o.string("error_summary")?.split('/')?.filter { it.isNotEmpty() && it != ".." && it != "." }?.let { out += it }
        return out
    }

    private fun notFound(body: String): Boolean {
        val t = tags(body)
        return t.size >= 2 && (t[0] == "path" || t[0] == "path_lookup") && (t[1] == "not_found" || t[1] == "not_file")
    }

    private fun rpc(path: String, payload: Map<String, Any>?): Pair<Int, String> {
        val b = Request.Builder().url("https://api.dropboxapi.com/2$path")
            .header("Authorization", "Bearer " + tokens.accessToken())
        if (payload != null) b.post(arg(payload).toByteArray().toRequestBody(JSON_TYPE)) else b.post(ByteArray(0).toRequestBody(null))
        http.newCall(b.build()).execute().use { r -> return r.code to (r.body?.string().orEmpty()) }
    }

    override fun put(key: String, data: ByteArray) {
        validateKey(key)
        val req = Request.Builder().url("https://content.dropboxapi.com/2/files/upload")
            .header("Authorization", "Bearer " + tokens.accessToken())
            .header("Dropbox-API-Arg", arg(linkedMapOf("path" to remotePath(key), "mode" to "overwrite", "autorename" to false, "mute" to true)))
            .post(data.toRequestBody(OCTET)).build()
        http.newCall(req).execute().use { if (!it.isSuccessful) throw it.failure("dropbox upload") }
    }

    override fun get(key: String): ByteArray {
        validateKey(key)
        val req = Request.Builder().url("https://content.dropboxapi.com/2/files/download")
            .header("Authorization", "Bearer " + tokens.accessToken())
            .header("Dropbox-API-Arg", arg(mapOf("path" to remotePath(key))))
            .post(ByteArray(0).toRequestBody(null)).build()
        http.newCall(req).execute().use { r ->
            if (r.code == 409) {
                val body = r.body?.string().orEmpty()
                if (notFound(body)) throw ObjectNotFound(key)
                throw java.io.IOException("dropbox download: HTTP 409: ${body.take(200)}")
            }
            if (!r.isSuccessful) throw r.failure("dropbox download")
            return r.bytes()
        }
    }

    override fun delete(key: String) {
        validateKey(key)
        val (code, body) = rpc("/files/delete_v2", mapOf("path" to remotePath(key)))
        if (code == 409 && notFound(body)) return
        if (code !in 200..299) throw java.io.IOException("dropbox delete: HTTP $code: ${body.take(200)}")
    }

    override fun list(prefix: String): List<ObjectInfo> {
        var root = remotePath("")
        if (root == "/") root = ""
        root = root.trimEnd('/')
        val base = root.lowercase() + "/"
        var endpoint = "/files/list_folder"
        var payload: Map<String, Any> = linkedMapOf("path" to root, "recursive" to true)
        val out = ArrayList<ObjectInfo>()
        while (true) {
            val (code, body) = rpc(endpoint, payload)
            if (code == 409 && notFound(body)) return emptyList()
            if (code !in 200..299) throw java.io.IOException("dropbox list: HTTP $code: ${body.take(200)}")
            val page = J.parse(body).jsonObject
            for (e in page.array("entries") ?: emptyList()) {
                val m = e as? JsonObject ?: continue
                if (m.string(".tag") != "file") continue
                val full = m.string("path_display")?.takeIf { it.isNotEmpty() } ?: m.string("path_lower").orEmpty()
                if (full.length < base.length || !full.substring(0, base.length).equals(base, ignoreCase = true)) {
                    throw java.io.IOException("dropbox list: $full is not under $root/")
                }
                val key = full.substring(base.length)
                if (key.startsWith(prefix)) out += ObjectInfo(key, m.long("size") ?: 0)
            }
            if (page.bool("has_more") != true) return out
            endpoint = "/files/list_folder/continue"
            payload = mapOf("cursor" to page.string("cursor").orEmpty())
        }
    }

    override fun ping() {
        val (code, body) = rpc("/users/get_current_account", null)
        if (code !in 200..299) throw java.io.IOException("dropbox check: HTTP $code: ${body.take(200)}")
    }

    fun account(): String {
        val (code, body) = rpc("/users/get_current_account", null)
        if (code !in 200..299) return ""
        val o = J.parse(body).jsonObject
        return o.string("email") ?: o.obj("name")?.string("display_name").orEmpty()
    }
}

// ---------------------------------------------------------------- Google Drive

/**
 * `provider/gdrive.go`: the drive.file scope; files in one folder at the top
 * of My Drive, each tagged with appProperties.sandKey = its key, which is how
 * they are found again.
 */
class GDriveStore(private val http: OkHttpClient, o: Map<String, String>, onCredentials: (Map<String, String>) -> Unit) : ObjectStore {
    private val folderName = o["folder"].orEmpty().trim().trim('/')
    private val folderId = o["folder_id"].orEmpty().trim()
    private val tokens = TokenSource(http, OAuth.GOOGLE.tokenUrl, o["client_id"].orEmpty(), o["client_secret"].orEmpty(),
        o["refresh_token"].orEmpty(), o["access_token"].orEmpty()) { onCredentials(mapOf("refresh_token" to it)) }
    private var resolved: String? = null
    private val ids = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val api = "https://www.googleapis.com/drive/v3"
    private val upload = "https://www.googleapis.com/upload/drive/v3"
    private val folderMime = "application/vnd.google-apps.folder"

    private fun auth(b: Request.Builder) = b.header("Authorization", "Bearer " + tokens.accessToken())

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    @Synchronized
    private fun folder(): String {
        if (folderId.isNotEmpty()) return folderId
        if (folderName.isEmpty()) return ""
        resolved?.let { return it }
        val found = query("name='${esc(folderName)}' and mimeType='$folderMime' and 'root' in parents and trashed=false")
        val id = found.firstOrNull()?.first ?: run {
            val body = J.encode(JsonObject(linkedMapOf("name" to J.str(folderName), "mimeType" to J.str(folderMime),
                "parents" to JsonArray(listOf(J.str("root"))))))
            val req = auth(Request.Builder().url("$api/files?fields=id")).post(body.toRequestBody("application/json; charset=UTF-8".toMediaType())).build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw r.failure("drive create folder")
                J.parse(r.body?.string().orEmpty()).jsonObject.string("id")
                    ?: throw java.io.IOException("drive create folder: $folderName was created but its ID was not reported")
            }
        }
        resolved = id
        return id
    }

    private fun scoped(q: String, folder: String) = "$q and '${esc(folder.ifEmpty { "root" })}' in parents"

    /** (id, key, size) for every file a query finds. */
    private fun query(q: String): List<Triple<String, String, Long>> {
        val out = ArrayList<Triple<String, String, Long>>()
        var page = ""
        while (true) {
            var url = "$api/files?q=${enc(q)}&fields=${enc("nextPageToken,files(id,name,size,appProperties)")}&pageSize=1000&spaces=drive"
            if (page.isNotEmpty()) url += "&pageToken=${enc(page)}"
            val o = http.newCall(auth(Request.Builder().url(url)).get().build()).execute().use { r ->
                if (!r.isSuccessful) throw r.failure("drive list")
                J.parse(r.body?.string().orEmpty()).jsonObject
            }
            for (f in o.array("files") ?: emptyList()) {
                val m = f as? JsonObject ?: continue
                val key = m.obj("appProperties")?.string("sandKey")?.takeIf { it.isNotEmpty() } ?: m.string("name").orEmpty()
                out += Triple(m.string("id").orEmpty(), key, m.string("size")?.toLongOrNull() ?: 0)
            }
            page = o.string("nextPageToken").orEmpty()
            if (page.isEmpty()) return out
        }
    }

    private fun idFor(key: String): String {
        ids[key]?.let { return it }
        val found = query(scoped("appProperties has {key='sandKey' and value='${esc(key)}'} and trashed=false", folder()))
        val id = found.firstOrNull()?.first ?: throw ObjectNotFound(key)
        ids[key] = id
        return id
    }

    override fun put(key: String, data: ByteArray) {
        val f = folder()
        val parent = f.ifEmpty { "root" }
        val meta = J.encode(JsonObject(linkedMapOf(
            "name" to J.str(key.removePrefix("/").replace("/", "_")),
            "appProperties" to JsonObject(mapOf("sandKey" to J.str(key))),
            "parents" to JsonArray(listOf(J.str(parent))),
        )))
        val boundary = "sand" + SandCrypto.randomBytes(12).toHex()
        val body = java.io.ByteArrayOutputStream()
        body.write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".toByteArray())
        body.write(meta)
        body.write("\r\n--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray())
        body.write(data)
        body.write("\r\n--$boundary--\r\n".toByteArray())
        val req = auth(Request.Builder().url("$upload/files?uploadType=multipart&fields=id"))
            .post(body.toByteArray().toRequestBody("multipart/related; boundary=$boundary".toMediaType())).build()
        val id = http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw r.failure("drive upload")
            J.parse(r.body?.string().orEmpty()).jsonObject.string("id")
                ?: throw java.io.IOException("drive upload: $key was stored but its ID was not reported")
        }
        ids[key] = id
        for ((other, _, _) in query(scoped("appProperties has {key='sandKey' and value='${esc(key)}'} and trashed=false", f))) {
            if (other != id) deleteFile(other)
        }
    }

    private fun deleteFile(id: String) {
        http.newCall(auth(Request.Builder().url("$api/files/${enc(id)}")).delete().build()).execute().use { r ->
            if (r.code == 404) return
            if (!r.isSuccessful) throw r.failure("drive delete")
        }
    }

    override fun get(key: String): ByteArray {
        val id = idFor(key)
        http.newCall(auth(Request.Builder().url("$api/files/${enc(id)}?alt=media")).get().build()).execute().use { r ->
            if (r.code == 404) { ids.remove(key); throw ObjectNotFound(key) }
            if (!r.isSuccessful) throw r.failure("drive download")
            return r.bytes()
        }
    }

    override fun delete(key: String) {
        val id = try { idFor(key) } catch (e: ObjectNotFound) { return }
        ids.remove(key)
        deleteFile(id)
    }

    override fun list(prefix: String): List<ObjectInfo> {
        val f = folder()
        val files = try {
            query(scoped("appProperties has {key='sandKey' and value!=''} and trashed=false", f))
        } catch (e: java.io.IOException) {
            query(scoped("trashed=false", f))
        }
        return files.filter { it.second.startsWith(prefix) }.map { ObjectInfo(it.second, it.third) }
    }

    override fun ping() {
        http.newCall(auth(Request.Builder().url("$api/about?fields=${enc("user(emailAddress)")}")).get().build()).execute().use { r ->
            if (!r.isSuccessful) throw r.failure("google drive check")
        }
    }

    fun account(): String = runCatching {
        http.newCall(auth(Request.Builder().url("$api/about?fields=${enc("user(emailAddress)")}")).get().build()).execute().use { r ->
            J.parse(r.body?.string().orEmpty()).jsonObject.obj("user")?.string("emailAddress").orEmpty()
        }
    }.getOrDefault("")
}
