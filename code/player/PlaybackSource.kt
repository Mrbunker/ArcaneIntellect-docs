package com.arcaneintellect.app.player

import java.io.File

internal data class PlaybackSource(val address: String, val description: String, val proxied: Boolean = false) {
    companion object {
        fun resolve(
            downloaded: File?,
            url: String,
            completeCache: (String) -> File?,
            streamingUrl: (String) -> String
        ): PlaybackSource? {
            downloaded?.takeIf { it.isPlayable() }?.let { return PlaybackSource(it.absolutePath, "本地下载文件") }
            if (url.isBlank()) return null
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) {
                return PlaybackSource(url, "本地或系统媒体源")
            }
            val complete = completeCache(url)
            complete?.takeIf { it.isPlayable() }?.let { return PlaybackSource(it.absolutePath, "本地完整缓存") }
            val address = streamingUrl(url)
            val proxied = address != url
            return PlaybackSource(address, if (proxied) "本地代理" else "直连上游", proxied)
        }

        private fun File.isPlayable() = isFile && canRead() && length() > 0
    }
}
