package com.jmreader.core

import kotlin.math.abs

/** 12×16 个色块的平均 RGB。用颜色和明暗边缘共同判断，不依赖标题或作者。 */
internal class CoverSignature private constructor(val bytes: ByteArray) {
    private fun channel(i: Int) = bytes[i].toInt() and 255

    private fun light(i: Int) = (channel(i) + 2 * channel(i + 1) + channel(i + 2)) / 4

    private val edges = IntArray(W * H) { i ->
        if (i % W == 0) 0 else (light(3 * i) - light(3 * i - 3)).coerceIn(-32, 32)
    }

    // 拒绝低信息量的纯色、空白封面。距离只用于排序，不当作概率。
    private val usable = edges.count { abs(it) >= 8 } >= 28

    fun distance(other: CoverSignature): Int? {
        if (!usable || !other.usable) return null
        var color = 0
        for (i in bytes.indices) {
            color += abs(channel(i) - other.channel(i))
            if (color > bytes.size * 15) return null
        }
        var edge = 0
        for (i in edges.indices) edge += abs(edges[i] - other.edges[i])
        return if (edge <= edges.size * 10) color + edge * 3 else null
    }

    companion object {
        private const val W = 12
        private const val H = 16
        const val WIDTH = W * 8
        const val HEIGHT = H * 8

        fun decode(bytes: ByteArray) = if (bytes.size == W * H * 3) CoverSignature(bytes) else null

        fun fromPixels(pixels: IntArray): CoverSignature {
            require(pixels.size == WIDTH * HEIGHT)
            val sums = IntArray(W * H * 3)
            for (i in pixels.indices) {
                val cell = ((i / WIDTH / 8) * W + (i % WIDTH / 8)) * 3
                val rgb = pixels[i]
                sums[cell] += (rgb ushr 16) and 255
                sums[cell + 1] += (rgb ushr 8) and 255
                sums[cell + 2] += rgb and 255
            }
            return CoverSignature(ByteArray(sums.size) { (sums[it] / 64).toByte() })
        }
    }
}

internal fun closestFavorite(id: String, cover: CoverSignature, favorites: Map<String, CoverSignature>): String? {
    if (id in favorites) return null
    var best: String? = null
    var distance = Int.MAX_VALUE
    for ((candidate, signature) in favorites) {
        val score = cover.distance(signature) ?: continue
        if (score < distance) {
            best = candidate
            distance = score
        }
    }
    return best
}
