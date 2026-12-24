package com.spotifry.music.data.cast

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/**
 * Hands songs to a TV or speaker on the home network: the device asks the phone for the address it was given and the
 * phone passes the bytes on. It listens only on the phone's address towards that device, only while connected, and
 * answers only addresses it gave out itself (128 random bits each); the oldest stop working as new ones are added.
 */
class SongServer(private val address: InetAddress) : Closeable {
    /** One thing to fetch. [length] is null for a live station; [open] reads from a byte position on. */
    class Track(val mime: String, val length: Long?, val open: (from: Long) -> InputStream)

    private val socket = ServerSocket(0, 16, address)
    private val tracks = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Track>() {
        // the song playing, the one before it and their covers
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Track>?) = size > 6
    })
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val room = Semaphore(MAX_CONNECTIONS)

    init {
        thread(isDaemon = true, name = "song-server") {
            while (!socket.isClosed) {
                val s = try { socket.accept() } catch (_: IOException) { break }
                if (!room.tryAcquire()) { s.close(); continue }
                open += s
                thread(isDaemon = true, name = "song-server-send") {
                    // a TV hangs up in the middle whenever it seeks or has enough: nothing to report
                    try { s.use(::answer) } catch (_: Exception) { } finally { open -= s; room.release() }
                }
            }
        }
    }

    /** The address the TV can fetch [track] from. */
    fun add(track: Track): String {
        val key = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        tracks[key] = track
        return "http://${address.hostAddress}:${socket.localPort}/$key.${extension(track.mime)}"
    }

    override fun close() { socket.close(); open.forEach { runCatching { it.close() } } }

    private fun answer(s: Socket) {
        s.soTimeout = 10_000
        val lines = readHead(s.getInputStream()) ?: return
        val out = s.getOutputStream()
        val (method, path) = lines.first().split(' ').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
        if (method != "GET" && method != "HEAD") return head(out, "405 Method Not Allowed", "Allow: GET, HEAD", "Content-Length: 0")
        val track = tracks[path.removePrefix("/").substringBefore('.')] ?: return head(out, "404 Not Found", "Content-Length: 0")
        val asked = lines.drop(1).firstOrNull { it.startsWith("Range:", ignoreCase = true) }?.substringAfter(':')?.trim()
        val total = track.length
        val range = if (asked != null && total != null) parseRange(asked, total) else null
        if (range != null && range.isEmpty()) return head(out, "416 Range Not Satisfiable", "Content-Range: bytes */$total", "Content-Length: 0")
        val from = range?.first ?: 0L
        val count = if (total == null) null else (range?.last ?: (total - 1)) - from + 1
        // opened before the answer starts, so a song that can't be read is an error the TV understands, not a silent cut
        val body = if (method == "GET") try { track.open(from) } catch (_: IOException) { return head(out, "502 Bad Gateway", "Content-Length: 0") } else null
        body.use {
            head(
                out, if (range != null) "206 Partial Content" else "200 OK",
                "Content-Type: ${track.mime}",
                if (count != null) "Content-Length: $count" else null,
                if (range != null) "Content-Range: bytes ${range.first}-${range.last}/$total" else null,
                if (total != null) "Accept-Ranges: bytes" else "Accept-Ranges: none",
                "transferMode.dlna.org: Streaming",
                // OP=01: the TV may ask for any part, which is how it seeks
                "contentFeatures.dlna.org: DLNA.ORG_OP=${if (total != null) "01" else "00"};DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            )
            if (body != null) send(body, out, count)
        }
    }

    private fun send(body: InputStream, out: OutputStream, count: Long?) {
        val buffer = ByteArray(32 * 1024)
        var left = count ?: Long.MAX_VALUE
        while (left > 0) {
            val n = body.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) break
            out.write(buffer, 0, n)
            left -= n
        }
        out.flush()
    }

    private fun head(out: OutputStream, status: String, vararg headers: String?) {
        out.write((listOfNotNull("HTTP/1.1 $status", *headers, "Connection: close").joinToString("\r\n") + "\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    companion object {
        private const val MAX_CONNECTIONS = 8
        private const val MAX_HEAD = 8 * 1024
        private val random = SecureRandom()

        /** The phone's own address on the network that reaches [host]. Nothing is sent: connecting a UDP socket only picks the way. */
        fun addressTowards(host: String): InetAddress = DatagramSocket().use { it.connect(InetAddress.getByName(host), 9); it.localAddress }

        private fun readHead(input: InputStream): List<String>? {
            val text = StringBuilder()
            while (!text.endsWith("\r\n\r\n")) {
                val c = input.read()
                if (c < 0 || text.length >= MAX_HEAD) return null
                text.append(c.toChar())
            }
            return text.trim().split("\r\n")
        }

        /** "bytes=5-", "bytes=5-9" or "bytes=-5" of [total] bytes. Null when it isn't one of those (then all of it is sent), empty when it lies past the end. */
        fun parseRange(text: String, total: Long): LongRange? {
            val m = Regex("""bytes=(\d*)-(\d*)""").matchEntire(text) ?: return null
            val a = m.groupValues[1].toLongOrNull(); val b = m.groupValues[2].toLongOrNull()
            return when {
                a != null -> a..minOf(b ?: Long.MAX_VALUE, total - 1)
                b != null -> maxOf(0, total - b) until total
                else -> null
            }
        }

        /** What a file is, from its first bytes: the only sure way, as a kept song has no name or type. Null when unknown. */
        fun audioType(head: ByteArray): String? {
            fun at(i: Int, s: String) = head.size >= i + s.length && s.indices.all { head[i + it] == s[it].code.toByte() }
            fun byte(i: Int) = head.getOrElse(i) { 0 }.toInt() and 0xFF
            return when {
                at(0, "fLaC") -> "audio/flac"
                at(4, "ftyp") -> "audio/mp4"
                at(0, "OggS") -> "audio/ogg"
                at(0, "RIFF") && at(8, "WAVE") -> "audio/wav"
                byte(0) == 0x1A && byte(1) == 0x45 && byte(2) == 0xDF && byte(3) == 0xA3 -> "audio/webm"
                at(0, "ID3") -> "audio/mpeg"
                // raw AAC and MP3 start with the same 11 bits; the two "layer" bits are 0 only for AAC
                byte(0) == 0xFF && byte(1) and 0xF6 == 0xF0 -> "audio/aac"
                byte(0) == 0xFF && byte(1) and 0xE0 == 0xE0 -> "audio/mpeg"
                else -> null
            }
        }

        // some TVs go by the ending of the address
        private fun extension(mime: String) = when (mime) {
            "audio/flac" -> "flac"; "audio/mp4" -> "m4a"; "audio/mpeg" -> "mp3"; "audio/wav" -> "wav"; "audio/ogg" -> "ogg"
            "audio/webm" -> "webm"; "audio/aac" -> "aac"; "image/png" -> "png"; "image/jpeg" -> "jpg"; else -> "bin"
        }
    }
}
