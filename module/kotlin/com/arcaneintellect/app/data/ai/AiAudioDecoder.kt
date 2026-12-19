package com.arcaneintellect.app.data.ai

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/**
 * 音频解码（设计稿 §7.2）：`MediaExtractor` 选音轨 → `MediaCodec` 解码
 * → 下混单声道 → 线性重采样到 16kHz → 16-bit little-endian PCM 顺序写文件。
 *
 * 边解边写：内存里只保留单个缓冲块，不把整首音频读进内存。
 * 任何「没有音轨 / 设备没有对应解码器 / 文件损坏」都统一抛
 * [UnsupportedAudioException]，由调用方显示「该音频暂不支持本地识别」。
 */
object AiAudioDecoder {

    class UnsupportedAudioException(message: String) : Exception(message)

    /**
     * 解码 [source] 并写入 [outPcm]（16kHz / 16bit / mono）。
     *
     * @param onProgress 0..100（按容器时长估算，仅在有 sampleTime 时回调）
     * @param isCancelled 返回 true 时尽快中止并抛出 [CancellationException]
     * @return 解码后音频的毫秒时长（由 PCM 字节数推算）
     */
    fun decodeToPcm16k(
        source: File,
        outPcm: File,
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Long {
        if (!source.isFile || source.length() <= 0L) {
            throw UnsupportedAudioException("音频文件不存在或为空")
        }
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var bos: BufferedOutputStream? = null
        var succeeded = false
        try {
            val mime: String
            val trackIndex: Int
            var durationUs = 0L
            try {
                extractor.setDataSource(source.absolutePath)
                var found = -1
                var foundMime: String? = null
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    val m = f.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (m.startsWith("audio/")) {
                        found = i
                        foundMime = m
                        durationUs = if (f.containsKey(MediaFormat.KEY_DURATION)) {
                            f.getLong(MediaFormat.KEY_DURATION)
                        } else {
                            0L
                        }
                        break
                    }
                }
                if (found < 0 || foundMime == null) {
                    throw UnsupportedAudioException("该音频暂不支持本地识别")
                }
                trackIndex = found
                mime = foundMime
            } catch (e: UnsupportedAudioException) {
                throw e
            } catch (e: Exception) {
                throw UnsupportedAudioException("该音频暂不支持本地识别")
            }

            extractor.selectTrack(trackIndex)
            val sourceFormat = extractor.getTrackFormat(trackIndex)
            val srcRate = sourceFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcChannels = sourceFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val inputFormat = MediaFormat.createAudioFormat(mime, srcRate, srcChannels).apply {
                for (key in arrayOf("csd-0", "csd-1", "csd-2")) {
                    sourceFormat.getByteBuffer(key)?.let { setByteBuffer(key, it) }
                }
            }

            codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw UnsupportedAudioException("该音频暂不支持本地识别")
            }
            try {
                codec.configure(inputFormat, null, null, 0)
                codec.start()
            } catch (e: Exception) {
                throw UnsupportedAudioException("该音频暂不支持本地识别")
            }

            outPcm.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val out = BufferedOutputStream(FileOutputStream(outPcm), 64 * 1024)
            bos = out

            var outRate = srcRate
            var outChannels = srcChannels
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var receivedFormat = false
            var pcmBytes = 0L

            fun makeResampler(): StreamingResampler {
                return StreamingResampler(outRate, AiPcm.TARGET_SAMPLE_RATE) { mono ->
                    val bytes = AiPcm.toPcm16(mono)
                    out.write(bytes)
                    pcmBytes += bytes.size
                }
            }

            var resampler: StreamingResampler? = null
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastPct = -1

            while (!outputDone) {
                if (isCancelled()) throw CancellationException("cancelled")

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inputBuf = codec.getInputBuffer(inIdx)
                        if (inputBuf == null) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val sampleSize = extractor.readSampleData(inputBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val sampleTime = extractor.sampleTime
                                codec.queueInputBuffer(inIdx, 0, sampleSize, sampleTime, 0)
                                extractor.advance()
                                if (durationUs > 0 && sampleTime >= 0) {
                                    // 输入阶段最多报到 60%，输出阶段再推进到 100%
                                    val pct = ((sampleTime * 60L) / durationUs).toInt().coerceIn(0, 60)
                                    if (pct >= lastPct + 2) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        outRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                        outChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        pcmEncoding = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }
                        receivedFormat = true
                        resampler = makeResampler()
                    }

                    outIdx >= 0 -> {
                        try {
                            val size = info.size
                            if (size > 0) {
                                if (!receivedFormat && resampler == null) resampler = makeResampler()
                                val buf = codec.getOutputBuffer(outIdx)
                                if (buf != null) {
                                    buf.position(info.offset)
                                    buf.limit(info.offset + size)
                                    val bytes = ByteArray(size)
                                    buf.get(bytes)
                                    val mono = toMono(bytes, outChannels, pcmEncoding)
                                    resampler?.feed(mono)
                                }
                            }
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                }
            }

            // 未知时长时在结束时补报 100
            if (lastPct < 100) onProgress(100)
            out.flush()
            succeeded = true
            return pcmBytes / 2L * 1000L / AiPcm.TARGET_SAMPLE_RATE
        } finally {
            runCatching { bos?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            if (!succeeded) runCatching { outPcm.delete() }
        }
    }

    private fun toMono(bytes: ByteArray, channels: Int, pcmEncoding: Int): FloatArray {
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val fb = java.nio.ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val floats = FloatArray(fb.remaining())
                fb.get(floats)
                AiPcm.mixToMono(floats, channels)
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                // 8-bit PCM 是无符号的，转成 -1..1 浮点
                val floats = FloatArray(bytes.size) { i -> ((bytes[i].toInt() and 0xFF) - 128) / 128f }
                AiPcm.mixToMono(floats, channels)
            }
            else -> AiPcm.pcm16BytesToMono(bytes, channels)
        }
    }
}
