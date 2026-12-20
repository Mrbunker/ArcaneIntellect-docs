package com.arcaneintellect.app.player

import android.graphics.Bitmap

/**
 * 封面模糊（防社死模式共用）。
 *
 * ## 为什么手写而不是用系统模糊
 *
 * - `RenderEffect` 要 API 31+，本工程 minSdk 28；
 * - 通知大图标只是一张 ≤256px 的小图，用「可分离盒式模糊」跑两遍即可得到
 *   近似高斯的效果，纯 Kotlin 实现，256px 上一次约几毫秒；
 * - 纯像素算法 [blurPixels] 不依赖 `android.graphics.Bitmap`，可以直接在
 *   JVM 单测里验证，而不必真机。
 *
 * 模糊半径按图片短边自适应：通知小图约 10px，列表缩略图更糊一些，
 * 播放器大封面也能糊到看不清内容，同时保留大致色块。
 */
object CoverBlur {

    /** 模糊强度系数：半径 = 短边 / [RADIUS_DIVISOR]，再夹到 [RADIUS_RANGE] 内 */
    private const val RADIUS_DIVISOR = 12
    private val RADIUS_RANGE = 6..40

    /**
     * 按图片尺寸计算模糊半径（像素）。
     */
    fun radiusFor(width: Int, height: Int): Int =
        (minOf(width, height) / RADIUS_DIVISOR).coerceIn(RADIUS_RANGE.first, RADIUS_RANGE.last)

    /**
     * 对 Bitmap 做模糊，返回一张新的 ARGB_8888 位图。
     * 入参为空或尺寸为 0 时原样返回，不让调用方额外判空。
     */
    fun blur(source: Bitmap, radius: Int = radiusFor(source.width, source.height)): Bitmap {
        if (radius <= 0 || source.width <= 0 || source.height <= 0) return source
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val blurred = blurPixels(pixels, w, h, radius)
        return Bitmap.createBitmap(blurred, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * 对 ARGB 像素数组做两遍可分离盒式模糊（水平 + 垂直各一遍，重复两轮）。
     *
     * 使用滑动窗口累加，复杂度 O(w·h)，与半径无关；边缘按最近像素钳制，
     * 避免半透明/黑边扩散进来。
     */
    fun blurPixels(pixels: IntArray, width: Int, height: Int, radius: Int): IntArray {
        if (width <= 0 || height <= 0 || radius <= 0) return pixels.copyOf()
        var current = pixels.copyOf()
        var next = IntArray(current.size)
        val r = radius.coerceAtMost(minOf(width, height))
        repeat(2) {
            boxBlurHorizontal(current, next, width, height, r)
            boxBlurVertical(next, current, width, height, r)
        }
        // 两轮之后结果在 current 里（因为 vertical 的 out 是 current）
        return current
    }

    private fun boxBlurHorizontal(src: IntArray, out: IntArray, width: Int, height: Int, radius: Int) {
        val window = radius * 2 + 1
        for (y in 0 until height) {
            val row = y * width
            var a = 0
            var r = 0
            var g = 0
            var b = 0
            for (i in -radius..radius) {
                val p = src[row + i.coerceIn(0, width - 1)]
                a += (p ushr 24) and 0xFF
                r += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                b += p and 0xFF
            }
            for (x in 0 until width) {
                out[row + x] = ((a / window) shl 24) or
                    ((r / window) shl 16) or
                    ((g / window) shl 8) or
                    (b / window)
                val removed = src[row + (x - radius).coerceIn(0, width - 1)]
                val added = src[row + (x + radius + 1).coerceIn(0, width - 1)]
                a += ((added ushr 24) and 0xFF) - ((removed ushr 24) and 0xFF)
                r += ((added shr 16) and 0xFF) - ((removed shr 16) and 0xFF)
                g += ((added shr 8) and 0xFF) - ((removed shr 8) and 0xFF)
                b += (added and 0xFF) - (removed and 0xFF)
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, out: IntArray, width: Int, height: Int, radius: Int) {
        val window = radius * 2 + 1
        for (x in 0 until width) {
            var a = 0
            var r = 0
            var g = 0
            var b = 0
            for (i in -radius..radius) {
                val p = src[i.coerceIn(0, height - 1) * width + x]
                a += (p ushr 24) and 0xFF
                r += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                b += p and 0xFF
            }
            for (y in 0 until height) {
                out[y * width + x] = ((a / window) shl 24) or
                    ((r / window) shl 16) or
                    ((g / window) shl 8) or
                    (b / window)
                val removed = src[(y - radius).coerceIn(0, height - 1) * width + x]
                val added = src[(y + radius + 1).coerceIn(0, height - 1) * width + x]
                a += ((added ushr 24) and 0xFF) - ((removed ushr 24) and 0xFF)
                r += ((added shr 16) and 0xFF) - ((removed shr 16) and 0xFF)
                g += ((added shr 8) and 0xFF) - ((removed shr 8) and 0xFF)
                b += (added and 0xFF) - (removed and 0xFF)
            }
        }
    }
}
