package com.arcaneintellect.app.data.audio

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

class LocalAudioProxyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val audio = ByteArray(1024 * 128) { ((it * 31) xor (it / 19)).toByte() }
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var origin: HttpServer
    private lateinit var store: AudioCacheStore
    private lateinit var proxy: LocalAudioProxy
    private lateinit var url: String
    private lateinit var id: String
    @Volatile private var ignoreRange = false
    @Volatile private var wrongRange = false

    @Before fun setUp() {
        origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        origin.createContext("/track") { exchange ->
            val header = exchange.requestHeaders.getFirst("Range")
            requests.add(header ?: "full")
            val range = ByteRange.parse(header).takeUnless { ignoreRange }
            val start = range?.from?.toInt() ?: 0
            val end = range?.to?.toInt() ?: audio.lastIndex
            if (range != null) {
                val shift = if (wrongRange) -1 else 0
                exchange.responseHeaders.add("Content-Range", "bytes ${start+shift}-${end+shift}/${audio.size}")
            }
            exchange.sendResponseHeaders(if (range == null) 200 else 206, (end - start + 1).toLong())
            exchange.responseBody.use { it.write(audio, start, end - start + 1) }
        }
        origin.start()
        url = "http://127.0.0.1:${origin.address.port}/track"
        id = AudioCacheStore.idFor(url)
        startProxy()
    }

    private fun startProxy() {
        store = AudioCacheStore().apply { init(tmp.root) }
        proxy = LocalAudioProxy(store).apply { start() }
    }

    @After fun tearDown() {
        proxy.stop()
        origin.stop(0)
        TrackCacheLedger.clear()
    }

    private fun get(start: Int, end: Int): ByteArray {
        val conn = URL(proxy.localUrlFor(url)).openConnection() as HttpURLConnection
        conn.setRequestProperty("Range", "bytes=$start-$end")
        return try {
            assertEquals(206, conn.responseCode)
            assertEquals("bytes $start-$end/${audio.size}", conn.getHeaderField("Content-Range"))
            conn.inputStream.use { it.readBytes() }
        } finally { conn.disconnect() }
    }

    private fun checkRange(start: Int, end: Int) {
        assertArrayEquals(audio.copyOfRange(start, end + 1), get(start, end))
    }

    @Test fun coldResumeAndGapUseOnlyMissingBytes() {
        // Legacy prefix without index metadata.
        store.appendPart(id, audio, 0, 1000)
        checkRange(600, 1300)
        assertEquals(listOf("bytes=1000-"), requests.toList())
        checkRange(9000, audio.lastIndex)
        assertFalse(store.isComplete(id))
        proxy.stop()
        startProxy()
        requests.clear()
        checkRange(9050, 10000)
        checkRange(0, 1300)
        assertTrue(requests.isEmpty())
        checkRange(800, audio.lastIndex)
        assertEquals(listOf("bytes=1301-8999"), requests.toList())
        assertArrayEquals(audio, store.completeFile(id)!!.readBytes())
        assertEquals(audio.size.toLong(), store.snapshot(0).usedBytes)
    }

    @Test fun coldPrepareAndOpenEndedSeekCanStartWithOriginOffline() {
        checkRange(0, 1023)
        checkRange(32000, audio.lastIndex)
        proxy.stop()
        startProxy()
        origin.stop(0)

        val prepare = URL(proxy.localUrlFor(url)).openConnection() as HttpURLConnection
        try {
            assertEquals(200, prepare.responseCode)
            assertEquals(audio.size.toLong(), prepare.contentLengthLong)
            prepare.inputStream.use {
                val prefix = ByteArray(1024)
                java.io.DataInputStream(it).readFully(prefix)
                assertArrayEquals(audio.copyOfRange(0, 1024), prefix)
            }
        } finally { prepare.disconnect() }

        val seek = URL(proxy.localUrlFor(url)).openConnection() as HttpURLConnection
        seek.setRequestProperty("Range", "bytes=33000-")
        try {
            assertEquals(206, seek.responseCode)
            assertArrayEquals(audio.copyOfRange(33000, audio.size), seek.inputStream.use { it.readBytes() })
        } finally { seek.disconnect() }
    }

    @Test fun lateRequestFromPreviousTrackCannotTakeTheNewTracksBudget() {
        val newTrack = "next"
        TrackCacheLedger.startFor(newTrack, 100)
        TrackCacheLedger.record(40)
        checkRange(0, 127)
        assertEquals(60L, TrackCacheLedger.remainingFor(newTrack))
        assertEquals(0L, store.cachedBytes(id))
    }

    @Test fun perTrackCapCountsOnlyNewBytesAcrossRanges() {
        TrackCacheLedger.startFor(id, 100)
        checkRange(500, 559)
        checkRange(520, 599)
        checkRange(0, 199)
        assertEquals(100L, store.snapshot(0).usedBytes)
        assertEquals(100L, TrackCacheLedger.spentBytes())
        assertFalse(store.isComplete(id))
    }

    @Test fun ignoredRangeDoesNotDuplicatePrefix() {
        checkRange(0, 900)
        ignoreRange = true
        checkRange(700, audio.lastIndex)
        assertArrayEquals(audio, store.completeFile(id)!!.readBytes())
    }

    @Test fun mismatchedRangeCannotCorruptPrefix() {
        checkRange(0, 900)
        wrongRange = true
        val received = runCatching { get(700, audio.lastIndex) }.getOrDefault(byteArrayOf())
        assertTrue(received.size <= 201)
        assertEquals(901L, store.cachedBytes(id))
        assertFalse(store.isComplete(id))
    }

    @Test fun concurrentOverlappingRequestsPreserveBytesAndCleanup() {
        checkRange(0, 63)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val reads = listOf(6000, 8000, 9000, 6000).map { from ->
                pool.submit { checkRange(from, 12000) }
            }
            reads.forEach { it.get() }
        } finally { pool.shutdownNow() }
        val status = store.snapshot(0)
        assertEquals(1, status.partialCount)
        assertEquals(status.usedBytes, store.delete(id))
        assertEquals(0, store.snapshot(0).totalCount)
    }
}
