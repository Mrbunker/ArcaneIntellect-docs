package com.arcaneintellect.app.data.audio

import com.arcaneintellect.app.data.diag.HttpLog
import com.arcaneintellect.app.data.prefs.AppPrefs
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **本地音频代理** —— "边播边缓存"的实现。
 *
 * ## 为什么要有一个代理
 *
 * Android 的 `MediaPlayer` 只接受 URL（或只读的 `MediaDataSource`），
 * **没有** Flutter `just_audio` 那种"自定义 `StreamAudioSource`"的钩子，
 * 也没有"把流写进磁盘"的开关。所以拿不到它正在读的字节。
 *
 * 但它的请求是可以被**指向**别处的：让它连 `127.0.0.1`，由我们来转发。
 * 转发时数据必然经过我们手里 —— 那就顺手写一份到磁盘。
 *
 * ```
 * MediaPlayer ──Range 请求──> 127.0.0.1:PORT ──转发──> CDN
 *                  ↑                            │
 *                  └──── 字节同时喂给播放器 ──────┘
 *                                 └─ 同时追加写 .part（边播边缓存）
 * ```
 *
 * 这与参考实现（`testAsmrOne/lib/src/services/caching_stream_audio_source.dart`）
 * 是**同一套机制**，只是 Flutter 那边在进程内做，我们这边要过一层回环 HTTP。
 *
 * 已缓存的区间直接从磁盘读取。每个上游缺口按绝对偏移落盘，
 * 只有和前缀相接的区间才并入 .part。
 *
 * ## 缓存量由播放器驱动（天然限速）
 *
 * 代理**不会**抢在播放器前面把整首拉完：喂给播放器的 `output.write` 会阻塞，
 * 直到它把数据取走（受它自己的缓冲大小约束）。所以"播放器读多少，
 * 就跟着缓存多少" —— 这是天然的限速，不需要任何额度去模拟它。
 *
 * 唯一的封顶是**用户可配的单曲上限**（见 [TrackCacheLedger]）：
 * 一首曲子最多缓存多少。大体积音轨（WAV/FLAC 实测到 92MB）需要它足够大
 * 才能在一次播放里缓存完整。
 */
class LocalAudioProxy(private val store: AudioCacheStore) {

    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "audio-proxy").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)

    /** 本机回环地址上的端口；未启动时为 0 */
    @Volatile
    var port: Int = 0
        private set

    val isRunning: Boolean get() = running.get()

    fun start() {
        if (running.get()) return
        val socket = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK))
        server = socket
        port = socket.localPort
        running.set(true)
        pool.execute {
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    // 停止时 accept 必然抛异常，这是正常的退出路径
                    break
                }
                pool.execute { handleClient(client) }
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        port = 0
    }

    /**
     * 生成交给 `MediaPlayer.setDataSource` 的本地地址。
     *
     * 上游 URL 放进查询参数（URL-safe base64）。为什么要带上游 URL 而不是
     * 服务端给的那个 `hash`：实测同一个作品的不同音轨 URL 前缀可能完全不同
     * （`/media/stream/voice/…` 与 `/media/stream/daily/2026-10-16/…`），
     * 而我们要用**同一份字节**去归并缓存，直接带 URL 最没有歧义。
     */
    fun localUrlFor(upstreamUrl: String): String {
        val id = AudioCacheStore.idFor(upstreamUrl)
        val src = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(upstreamUrl.toByteArray(Charsets.UTF_8))
        return "http://$LOOPBACK:$port$PATH_PREFIX/$id?src=$src"
    }

    // ─────────────────────────── 请求处理 ───────────────────────────

    private fun handleClient(client: Socket) {
        // 调试期把日志落盘，便于用 adb 验证代理究竟收到了什么请求
        // （内存缓冲无法从外部读取）。release 下 flushToFile 是空操作。
        try {
            handleClientInner(client)
        } finally {
            HttpLog.flushToFile()
        }
    }

    private fun handleClientInner(client: Socket) {
        try {
            client.use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val input = socket.getInputStream().buffered()
                val output = BufferedOutputStream(socket.getOutputStream())

                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeSimple(output, 400, "Bad Request")
                    return
                }
                val method = parts[0].uppercase()
                val path = parts[1]

                // 读掉请求头（我们需要 Range）
                var rangeHeader: String? = null
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                HttpLog.request("代理 $method ${path.substringBefore('?')}  Range=${rangeHeader ?: "(无)"}")

                val target = parseTarget(path)
                if (target == null) {
                    writeSimple(output, 404, "Not Found")
                    return
                }

                serve(target, rangeHeader, output, method)
            }
        } catch (e: Exception) {
            HttpLog.request("代理处理请求失败：${e.message}")
        }
    }

    private fun serve(target: Target, header: String?, output: OutputStream, method: String) {
        val id = target.id
        val range = ByteRange.parse(header)
        val complete = store.completeFile(id)?.takeIf { it.isFile }
        var total = complete?.length() ?: store.knownTotal(id)
        TrackCacheLedger.claimFor(id, AppPrefs.perTrackCacheLimitMb.value.toLong() * 1024 * 1024)

        // Old .part files have no saved total. Request only the first missing bytes
        // and use that same response after serving the existing prefix.
        val start = range?.from ?: 0L
        var pendingStart = start
        var pending: HttpURLConnection? = null
        try {
            if (total <= 0) {
                val prefix = store.cachedBytes(id)
                val probe = if (start < prefix) prefix else start
                val upstreamRange = if (probe != start) "bytes=$probe-" else range?.let { "bytes=${it.text}" }
                pendingStart = probe
                pending = openUpstream(target.upstreamUrl, upstreamRange)
                if (pending.responseCode == 416 && probe != start) {
                    pending.disconnect()
                    pendingStart = start
                    pending = openUpstream(target.upstreamUrl, range?.let { "bytes=${it.text}" })
                }
                if (pending.responseCode != 200 && pending.responseCode != 206) {
                    writeSimple(output, if (pending.responseCode == 416) 416 else 502, "Upstream ${pending.responseCode}")
                    return
                }
                val info = responseRange(pending)
                if (pending.responseCode == 206 && info.start != pendingStart) {
                    writeSimple(output, 502, "Invalid Content-Range")
                    return
                }
                total = info.total
                if (total <= 0) {
                    // Unknown length: relay the original request with its actual response headers.
                    if (probe != start) {
                        pending.disconnect()
                        pending = openUpstream(target.upstreamUrl, range?.let { "bytes=${it.text}" })
                    }
                    relayUnknown(pending, output, method)
                    return
                }
                store.observeTotal(id, total)
            }
            if (complete != null) store.touch(id, target.upstreamUrl, total, System.currentTimeMillis())
            if (start >= total) {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                return
            }
            val end = minOf(range?.to ?: total - 1, total - 1)
            val status = if (range == null) "200 OK" else "206 Partial Content"
            val headers = buildString {
                append("HTTP/1.1 $status\r\n")
                if (range != null) append("Content-Range: bytes $start-$end/$total\r\n")
                append("Content-Length: ${end - start + 1}\r\nAccept-Ranges: bytes\r\n")
                append("Content-Type: application/octet-stream\r\nConnection: close\r\n\r\n")
            }
            output.write(headers.toByteArray(Charsets.ISO_8859_1))
            output.flush()
            if (method == "HEAD") return
            var cursor = start
            val buffer = ByteArray(BUFFER_SIZE)
            while (cursor <= end) {
                val local = store.openSlice(id, cursor, total)
                if (local != null) {
                    val n = minOf(local.length, end - cursor + 1)
                    HttpLog.request("代理命中磁盘缓存：offset=$cursor bytes=$n")
                    local.input.use { transfer(it, output, buffer, n) }
                    output.flush()
                    cursor += n
                    continue
                }
                val last = minOf(end, store.nextSpan(id, cursor)?.minus(1) ?: end)
                if (pending != null && pendingStart > cursor) {
                    pending.disconnect()
                    pending = null
                }
                val requestedStart = if (pending != null) pendingStart else cursor
                val wasPending = pending != null
                val conn = pending ?: openUpstream(target.upstreamUrl, "bytes=$cursor-$last")
                pending = null
                try {
                    val info = responseRange(conn)
                    if (info.total != total) {
                        store.observeTotal(id, info.total)
                        throw IOException("Audio length changed")
                    }
                    if (conn.responseCode == 206 && info.start != requestedStart) {
                        throw IOException("Unexpected upstream range start")
                    }
                    if (info.end < cursor) {
                        if (wasPending) continue
                        throw IOException("Upstream range ends before requested position")
                    }
                    conn.inputStream.use { input ->
                        skipExactly(input, cursor - info.start)
                        val n = minOf(info.end, last) - cursor + 1
                        transfer(input, output, buffer, n) { offset, size ->
                            synchronized(TrackCacheLedger) {
                                val budget = TrackCacheLedger.remainingFor(id)
                                if (budget > 0) {
                                    val written = runCatching {
                                        store.cacheChunk(id, cursor + offset, buffer, size, total, budget)
                                    }.getOrDefault(0L)
                                    TrackCacheLedger.record(written)
                                }
                            }
                        }
                        cursor += n
                    }
                } finally {
                    conn.disconnect()
                }
            }
            output.flush()
        } finally {
            pending?.disconnect()
        }
    }

    private data class UpstreamRange(val start: Long, val end: Long, val total: Long)

    private fun responseRange(conn: HttpURLConnection): UpstreamRange {
        val length = conn.contentLengthLong
        if (conn.responseCode == 200) return UpstreamRange(0, length - 1, length)
        if (conn.responseCode != 206) throw IOException("Upstream HTTP ${conn.responseCode}")
        val fields = CONTENT_RANGE.matchEntire(conn.getHeaderField("Content-Range").orEmpty())
            ?.groupValues ?: throw IOException("Invalid Content-Range")
        val start = fields[1].toLong()
        val end = fields[2].toLong()
        val total = fields[3].toLongOrNull() ?: -1L
        if (start > end || (total >= 0 && end >= total) || (length >= 0 && length != end - start + 1)) {
            throw IOException("Inconsistent Content-Range")
        }
        return UpstreamRange(start, end, total)
    }

    private fun relayUnknown(conn: HttpURLConnection, output: OutputStream, method: String) {
        responseRange(conn)
        val headers = buildString {
            append("HTTP/1.1 ").append(if (conn.responseCode == 206) "206 Partial Content" else "200 OK")
            for (name in listOf("Content-Range", "Content-Length", "Content-Type", "Accept-Ranges")) {
                conn.getHeaderField(name)?.let { append("\r\n$name: $it") }
            }
            append("\r\nConnection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (method != "HEAD") conn.inputStream.use { it.copyTo(output) }
        output.flush()
    }

    private fun skipExactly(input: InputStream, length: Long) {
        var remaining = length
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) remaining -= skipped
            else if (input.read() < 0) throw EOFException()
            else remaining--
        }
    }

    private inline fun transfer(input: InputStream, output: OutputStream, buffer: ByteArray, length: Long,
                                beforeWrite: (Long, Int) -> Unit = { _, _ -> }) {
        var offset = 0L
        while (offset < length) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), length - offset).toInt())
            if (n <= 0) throw EOFException("Truncated audio")
            beforeWrite(offset, n)
            output.write(buffer, 0, n)
            offset += n
        }
    }

    private fun openUpstream(url: String, rangeHeader: String?): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        // 透传播放器给的 Range；没有就不带（上游会回 200 全文）
        rangeHeader?.let { conn.setRequestProperty("Range", it) }
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept-Encoding", "identity")
        return conn
    }

    private fun parseTarget(path: String): Target? {
        val clean = path.substringBefore('?')
        if (!clean.startsWith("$PATH_PREFIX/")) return null
        val id = clean.removePrefix("$PATH_PREFIX/")
        if (id.isBlank()) return null

        val query = path.substringAfter('?', "")
        val src = query.split('&')
            .firstOrNull { it.startsWith("src=") }
            ?.removePrefix("src=")
            ?: return null

        val upstreamUrl = runCatching {
            String(Base64.getUrlDecoder().decode(src), Charsets.UTF_8)
        }.getOrNull() ?: return null

        if (id != AudioCacheStore.idFor(upstreamUrl)) return null
        return Target(id = id, upstreamUrl = upstreamUrl)
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun writeSimple(output: OutputStream, code: Int, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $message\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private data class Target(val id: String, val upstreamUrl: String)

    companion object {
        private val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
        private const val LOOPBACK = "127.0.0.1"
        const val PATH_PREFIX = "/audio"
        private const val BUFFER_SIZE = 64 * 1024
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14)"


    }
}
