package com.github.jing332.common.audio.exo

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.github.jing332.common.audio.Sonic
import java.nio.ByteBuffer


@OptIn(UnstableApi::class)
class SonicAudioProcessor() : BaseAudioProcessor() {
    private lateinit var sonic: Sonic

    /**
     * 12-07 深夜：流结束标志。
     *
     * 置位后 [getOutput] 负责把 Sonic 内部剩余样本全部吐出（见该函数注释）。
     * 用 [flush] 复位——每段音频开始前管线会 flush，标志随之归零。
     */
    private var inputEnded = false

    var speed: Float
        get() = sonic.speed
        set(value) {
            sonic.setSpeed(value)
        }

    var volume: Float
        get() = sonic.volume
        set(value) {
            sonic.setVolume(value)
        }

    var pitch: Float
        get() = sonic.pitch
        set(value) {
            sonic.setPitch(value)
        }

    var rate: Float
        get() = sonic.rate
        set(value) {
            sonic.setRate(value)
        }


    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        sonic = Sonic(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val position = inputBuffer.position()
        val limit = inputBuffer.limit()
        val size = limit - position

        // Allocate a new output buffer with the same size as the input buffer.
        val buffer = ByteArray(size)
        // Copy the input buffer to the output buffer.
        for (i in 0 until size) {
            buffer[i] = inputBuffer[position + i] // Corrected index
        }

        sonic.writeBytesToStream(buffer, size)

        val outSize = sonic.samplesAvailable()
        val outputBuffer = replaceOutputBuffer(outSize)
        sonic.readBytesFromStream(outputBuffer, outSize)

        // Update the positions and limits of the input and output buffers.
        inputBuffer.position(inputBuffer.limit())
        outputBuffer.flip()
    }

    /**
     * 取出输出缓冲（12-07 深夜修「每段末尾被砍」）。
     *
     * ## 原实现的 bug
     *
     * 旧代码只在 [queueInput] 里「写进去 + 立刻读出来」，而 [onQueueEndOfStream] 里
     * 只调用 `sonic.flushStream()` **却不把输出取出来**。Sonic 变速时内部必然存着一小段
     * 前瞻缓冲（`numInputSamples` / pitch 缓冲），flushStream 只是把这些剩余样本推进
     * Sonic 的输出缓冲区，**真正交付给下游靠 getOutput**。旧实现没人取 ⇒ 每段音频的
     * 尾部一截被静默丢弃。
     *
     * 用户 12-07 听感反馈（主判据）：「两段音频播放的间隔太短，而且段末尾容易被砍，
     * 从拉平语速音量之后出现」。时间点与代码完全吻合：
     * - 12-06 前语速倍率恒 1.0 ⇒ `needsSonic == false`，Sonic 根本不入管线，段尾正常；
     * - 12-06 起语速拉平生效 ⇒ Sonic 介入 ⇒ 段尾被砍，听感即「尾巴没了、间隔变短」
     *   （因为缺的那几十毫秒正好是原音频末尾的自然收尾与呼吸间隙）。
     *
     * ## 为什么用「覆写 getOutput」而不是「在 onQueueEndOfStream 里一次性吐出」
     *
     * media3 的 `AudioProcessingPipeline` 在 EOS 之后是**逐级 drain** 的：
     * 每级 processor 的 `isEnded()` 为真且输出被消费完，才把 EOS 传给下一级、
     * 继续 `getOutput()` 取数据（见 AudioProcessingPipeline.processData 字节码）。
     * 若在 `onQueueEndOfStream` 里一次性写满 outputBuffer，只要管线当次没取完，
     * 后续就没有第二次机会；而按官方 `androidx.media3...SonicAudioProcessor` 的做法
     * ——EOS 标记 + 在 `getOutput()` 里按 `sonic.samplesAvailable()` 反复取——
     * 才能与管线的 drain 循环对齐，最后一滴也不会丢。
     *
     * ## 与 Music 官方实现的对照
     *
     * media3 自带的 SonicAudioProcessor 同样是「queueEndOfStream 只打标记、
     * getOutput 里主动取残余」，本修法与之一致（官方那份调的是 sonic.queueEndOfStream，
     * 本仓 Sonic 对应方法是 flushStream，语义相同）。
     */
    override fun getOutput(): ByteBuffer {
        // 先把基类已产出的缓冲交出去；有数据时直接返回，等下次再来取残余
        val base = super.getOutput()
        if (base !== AudioProcessor.EMPTY_BUFFER) return base

        // 基类缓冲已空。若流已结束，把 Sonic 里剩下的样本取出来
        if (inputEnded) {
            val outSize = sonic.samplesAvailable()
            if (outSize > 0) {
                val outputBuffer = replaceOutputBuffer(outSize)
                sonic.readBytesFromStream(outputBuffer, outSize)
                outputBuffer.flip()
                return outputBuffer
            }
        }
        return AudioProcessor.EMPTY_BUFFER
    }

    override fun onFlush() {
        super.onFlush()
        sonic.flushStream()
        inputEnded = false
    }

    override fun onQueueEndOfStream() {
        super.onQueueEndOfStream()
        // 只推进 Sonic 内部缓冲，真正的交付交给 getOutput（见该函数注释）。
        // 旧实现在这里取输出是取不到的：此刻管线还没开始 drain。
        sonic.flushStream()
        inputEnded = true
    }
}
