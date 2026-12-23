package com.github.jing332.tts.synthesizer

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 边读边攒的流包装（2026-12-23，配合 [UtteranceAudioCache]）。
 *
 * 目的：一笔请求的原始音频在**被解码/变速消费的同时**顺手攒一份完整副本，
 * 读完后由调用方决定要不要落缓存。
 *
 * ## 为什么必须等 EOF
 * 被 `stop()`/破窗掐断的流只会读到一半。半截音频进了缓存，下次命中就是「念到一半断掉」，
 * 比没有更糟（12-08 的老教训）。所以这里只在 [read] 返回 -1 时置 [ended]，
 * 调用方据此判断「这份副本是完整的」。
 *
 * ## 为什么不用 BufferedInputStream 再 copy 一遍
 * 那要多读一遍磁盘/内存；这里在 read 的返回值上就地追加，零额外读。
 */
class TeeInputStream(
    private val source: InputStream,
    /** 上限保护：超过就不攒了（[closedOut] 之后只透传，不影响播放）。 */
    private val maxBytes: Int = 4 * 1024 * 1024,
) : InputStream() {
    private val buffer = ByteArrayOutputStream(64 * 1024)

    /** 是否已经读到 EOF（= 这份副本是完整的）。 */
    @Volatile
    var ended: Boolean = false
        private set

    private var overflow = false

    override fun read(): Int {
        val b = source.read()
        if (b == -1) {
            ended = true
        } else if (!overflow) {
            if (buffer.size() < maxBytes) buffer.write(b) else overflow = true
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = source.read(b, off, len)
        if (n == -1) {
            ended = true
        } else if (n > 0 && !overflow) {
            if (buffer.size() + n <= maxBytes) buffer.write(b, off, n) else overflow = true
        }
        return n
    }

    override fun available(): Int = source.available()

    override fun close() = source.close()

    /** 攒下的完整副本；未读到 EOF 或溢出时返回 null（不赌半截）。 */
    fun collectedOrNull(): ByteArray? {
        if (!ended || overflow) return null
        val bytes = buffer.toByteArray()
        return bytes.takeIf { it.isNotEmpty() }
    }
}
