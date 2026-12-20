package com.arcaneintellect.app.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackTransitionTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun switchingDiscardsPreviousTrackStateButKeepsQueueSettings() {
        val old = PlayerState(workId = 5, index = 0, isPlaying = true, isPrepared = true,
            durationMs = 30000, positionMs = 12000, bufferedMs = 24000, error = "old",
            sleepTimerRemainingMs = 60000, playbackSpeed = 1.5f)
        assertEquals(PlayerState(workId = 5, index = 1, isBuffering = true,
            sleepTimerRemainingMs = 60000, playbackSpeed = 1.5f), old.preparingTrack(1))
    }

    @Test fun preparingKeepsTheServiceActiveAndPauseLetsItDetach() {
        val preparing = PlayerState().preparingTrack(1)
        assertTrue(preparing.playbackRequested)
        assertFalse(preparing.copy(isBuffering = false).playbackRequested)
    }

    @Test fun manualSkipWrapsAndRemainsIndependentOfAutomaticAdvance() {
        for (mode in PlayQueuePolicy.MODE_RANGE) {
            assertEquals(0, PlayQueuePolicy.manualNextIndex(mode, 1, 2, 0))
            assertEquals(1, PlayQueuePolicy.manualPrevIndex(mode, 0, 2, 0))
            assertEquals(-1, PlayQueuePolicy.completionIndex(mode, 1, 2, false, 0))
        }
    }

    @Test fun changingTrackCancelsPendingPauseAndKeepsUserGain() = runBlocking {
        var actual = 0f
        var paused = false
        val volume = PlaybackVolume(this) { actual = it }
        volume.setGain(1.5f)
        volume.setDucked(true)
        assertEquals(0.3f, actual, 0.0001f)
        volume.fadeOut(400, forUserPause = true) { paused = true }
        volume.cancelFade()
        volume.setDucked(false)
        assertFalse(volume.fadingToPause)
        assertFalse(paused)
        assertEquals(1.5f, actual, 0.0001f)
    }

    @Test fun downloadedAndCompleteAudioPrecedeNetwork() {
        val file = tmp.newFile().apply { writeText("audio") }
        val url = "https://example.test/track"
        val download = PlaybackSource.resolve(file, url, { error("unexpected cache lookup") }, { error("proxy") })
        val cache = PlaybackSource.resolve(tmp.newFile(), url, { file }, { error("proxy") })
        assertEquals(file.absolutePath, download?.address)
        assertEquals(file.absolutePath, cache?.address)
    }

    @Test fun localUrisAndMissingSourcesNeverReachHttpProxy() {
        for (url in listOf("file:///track.wav", "content://audio/tracks/2", "/cache/track.wav", "")) {
            val source = PlaybackSource.resolve(null, url, { error("HTTP cache") }, { error("HTTP proxy") })
            assertEquals(url.ifEmpty { null }, source?.address)
        }
    }

    @Test fun proxyFailureCanRetryOriginalAddressExactlyOnce() {
        val url = "https://example.test/track"
        assertTrue(PlaybackSource.resolve(null, url, { null }, { "http://127.0.0.1:123/audio" })!!.proxied)
        assertFalse(PlaybackSource.resolve(null, url, { null }, { it })!!.proxied)
    }
}
