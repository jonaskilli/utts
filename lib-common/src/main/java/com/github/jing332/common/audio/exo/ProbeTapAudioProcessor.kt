package com.github.jing332.common.audio.exo

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * 12-09 定位用探针：**纯旁路**，把流经本级的 PCM 原样复制一份攒起来，不改一个字节。
 *
 * 为什么需要它：12-09 晚两级探针已证明「100ms 滞后重复」**在管线里**——
 * dec-in（解码回调、管线之前）0 处命中，emit（管线出口）11 处命中。
 * 但管线有 5 级（静音跳过 / Sonic / 响度 / 总音量 / 重采样），只有逐级取样才能钉到那一级。
 *
 * ⚠️ 这是取证件，定位完成后应当整段删除，不要留在正式链路里。
 */
class ProbeTapAudioProcessor : BaseAudioProcessor() {

    /** 本级的采样率（来自 configure，重采样器之前都等于输入采样率） */
    var rate: Int = 0
        private set

    /** 本级的名字，只出现在日志里 */
    var tag: String = ""

    private val collector = ByteArrayOutputStream()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        rate = inputAudioFormat.sampleRate
        return inputAudioFormat
    }

    override fun isActive(): Boolean = true

    override fun queueInput(inputBuffer: ByteBuffer) {
        // 空输入必须早退：管线会送共享的 AudioProcessor.EMPTY_BUFFER，
        // 而自身 outputBuffer 若还没分配过就是同一个实例，put 会抛
        // IllegalArgumentException: The source buffer is this buffer。
        if (!inputBuffer.hasRemaining()) {
            replaceOutputBuffer(0)
            return
        }

        val dup = inputBuffer.duplicate()
        if (collector.size() < MAX_BYTES) {
            val tmp = ByteArray(dup.remaining())
            dup.get(tmp)
            collector.write(tmp, 0, tmp.size)
        }

        val output = replaceOutputBuffer(inputBuffer.remaining())
        output.put(inputBuffer)
        inputBuffer.position(inputBuffer.limit())
        output.flip()
    }

    /** 取走本级攒下的 PCM（一笔一份，读完即弃） */
    fun snapshot(): ByteArray = collector.toByteArray()

    private companion object {
        /** 最多攒 10 秒 @48k，防止异常长的一笔吃内存 */
        const val MAX_BYTES = 10 * 48000 * 2
    }
}
