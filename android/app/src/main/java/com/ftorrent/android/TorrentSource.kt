package com.ftorrent.android

import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

internal const val MAX_TORRENT_BYTES = 16 * 1024 * 1024

internal fun fetchTorrentMetadata(input: String): ByteArray {
    var uri = URI(input.trim())
    val deadline = SystemClock.elapsedRealtime() + 20_000L
    repeat(5) { hop ->
        val scheme = uri.scheme?.lowercase()
        check((scheme == "https" || scheme == "http") && uri.host != null && uri.userInfo == null) {
            "Enter a direct HTTP or HTTPS torrent URL without credentials."
        }
        val timeLeft = deadline - SystemClock.elapsedRealtime()
        check(timeLeft > 0) { "The torrent URL took too long to respond." }
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = minOf(timeLeft, 6000).toInt()
            connection.readTimeout = minOf(timeLeft, 6000).toInt()
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            if (status in setOf(301, 302, 303, 307, 308)) {
                val location = connection.getHeaderField("Location")
                check(hop < 4 && !location.isNullOrBlank()) { "The torrent URL redirected too many times or returned an invalid redirect." }
                val next = uri.resolve(location)
                check(scheme != "https" || next.scheme.equals("https", ignoreCase = true)) {
                    "The torrent host redirected to an insecure URL."
                }
                uri = next
            } else {
                check(status == 200) { "The torrent host returned HTTP $status." }
                check(!connection.contentType.orEmpty().contains("html", ignoreCase = true)) {
                    "The URL returned a web page. Use the direct torrent file link."
                }
                check(connection.contentLengthLong <= MAX_TORRENT_BYTES) { "The torrent metadata exceeds 16 MiB." }
                val encoding = connection.getHeaderField("Content-Encoding")
                check(encoding.isNullOrEmpty() || encoding.equals("identity", true)) {
                    "The torrent host used an unsupported content encoding."
                }
                return connection.inputStream.use { inputStream ->
                    val data = ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        check(SystemClock.elapsedRealtime() < deadline) { "The torrent URL took too long to respond." }
                        val count = inputStream.read(buffer)
                        if (count < 0) break
                        check(data.size() + count <= MAX_TORRENT_BYTES) { "The torrent metadata exceeds 16 MiB." }
                        data.write(buffer, 0, count)
                    }
                    data.toByteArray()
                }
            }
        } finally {
            connection.disconnect()
        }
    }
    throw IOException("Could not load the torrent URL.")
}
