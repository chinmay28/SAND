package com.sandvault.app.core.vault

import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder

/**
 * The end of a phone sign-in: a listener on 127.0.0.1 for the one redirect
 * the provider sends the browser back with, open only while a sign-in is.
 *
 * The browser on the phone reaches 127.0.0.1 as this app, so the redirect
 * lands here; the state parameter ties it to the sign-in that was started,
 * exactly as the server's `handleOAuthCallback` checks it. Where the port is
 * taken, the person pastes the address the browser was left on instead
 * ([parse]), as on the server.
 */
class OAuthCallback(private val port: Int = OAuth.REDIRECT_PORT, private val path: String = OAuth.REDIRECT_PATH) : AutoCloseable {
    private val socket = ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))

    val redirectUri: String get() = "http://127.0.0.1:${socket.localPort}$path"

    /** Waits up to [timeoutMs] for the redirect; null if none came. */
    fun await(timeoutMs: Int): Map<String, String>? {
        socket.soTimeout = timeoutMs
        while (true) {
            val client = try { socket.accept() } catch (e: SocketTimeoutException) { return null } catch (e: java.net.SocketException) { return null }
            client.use { c ->
                c.soTimeout = 10_000
                val line = c.getInputStream().bufferedReader().readLine().orEmpty()
                val target = line.split(' ').getOrNull(1).orEmpty()
                val ok = target.substringBefore('?') == path
                val body = if (ok) PAGE else "Not found"
                val out = c.getOutputStream()
                out.write(("HTTP/1.1 ${if (ok) "200 OK" else "404 Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body").toByteArray())
                out.flush()
                if (ok) return query(target.substringAfter('?', ""))
            }
        }
    }

    override fun close() = socket.close()

    companion object {
        private const val PAGE = "<!doctype html><meta name=viewport content='width=device-width'>" +
            "<body style='background:#0a0e17;color:#e2e8f0;font-family:monospace;padding:2em'>" +
            "<h1 style='color:#d97706'>SAND Vault</h1><p>Signed in. Go back to the SAND Vault app.</p>"

        fun query(q: String): Map<String, String> = q.split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }

        /** A pasted address (`handleOAuthExchange`): its query, or null if it is not one. */
        fun parse(url: String): Map<String, String>? {
            val t = url.trim()
            if (!t.contains('?')) return null
            return query(t.substringAfter('?').substringBefore('#'))
        }
    }
}

/**
 * What the phone app does not do yet, in one place: the About screen lists
 * it and docs/guide/android.md says the same.
 */
object PhoneScope {
    val NOT_YET = listOf(
        "Maintenance and repair: health checks, the deep check, stray and lost parts, reattaching shards",
        "Snapshots, sub vaults and replicas (a file's replica is erased with it, but none is made)",
        "Changing the password, paced re-encryption and reclaiming an inherited key",
        "Opening a vault that runs elsewhere as a second machine, and merging two indexes that both changed (a newer index from another machine is taken; a diverged one waits for a server to merge it)",
        "Exporting a recovery kit (import works)",
        "Sandy, the assistant",
        "Streaming, films and VLC hand-off, folder art and thumbnails",
        "Git mirrors, the WebDAV share and drive mounts",
        "Serving other devices, SAND TV included",
        "Files stored before chunking (convert them on a server)",
        "Moving or re-coding files between clouds, folder uploads, organizing and date fixing",
        "OneDrive, Box, SFTP, Proton Drive, iCloud and the other cloud backends (accounts a server connected stay in the vault, unused here)",
    )
}
