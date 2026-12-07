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
     * 流结束时 Sonic 内部是否还有未吐出的样本。
     *
     * ## 为什么必须覆写（12-07 复核揪出：只改 getOutput 是死路径）
     *
     * media3 1.8.0 的 `BaseAudioProcessor` 里：
     * - `queueEndOfStream()` **先** `inputEnded = true`，**再**回调 `onQueueEndOfStream()`；
     * - `isEnded()` = `inputEnded && outputBuffer === EMPTY_BUFFER`；
     * - `AudioProcessingPipeline.processData` 对 `isEnded()` 为真的 processor，
     *   **只把 EOS 传给下一级，不再调用它的 `getOutput()`**（字节码已核对）。
     *
     * 于是「在 getOutput 里按 samplesAvailable() 取残余」根本走不到：
     * queueEndOfStream 那一刻 outputBuffer 已被上次 getOutput 清成 EMPTY，
     * isEnded() 立刻为 true，管线自此不再问这一级要数据。
     * **这就是本次修复（3d9b05ee）最初版本无效的原因——段尾照旧被砍。**
     *
     * ## 正确的解法
     *
     * 让 `isEnded()` 在「Sonic 里还有残余」时返回 false，管线就会继续驱动这一级，
     * 走 `queueInput(EMPTY_BUFFER)` 分支，而 [queueInput] 前半段本来就会
     * `samplesAvailable()` → `readBytesFromStream()` 把残余吐出来，吐完
     * samplesAvailable() 归零，isEnded() 才返回 true。**三行，且复用已有 drain 逻辑。**
     */
    override fun isEnded(): Boolean {
        return super.isEnded() && sonic.samplesAvailable() == 0
    }

    override fun getOutput(): ByteBuffer {
        // 先把基类已产出的缓冲交出去；有数据时直接返回，等下次再来取残余
        val base = super.getOutput()
        if (base !== AudioProcessor.EMPTY_BUFFER) return base

        // 基类缓冲已空。若流已结束，把 Sonic 里剩下的样本取出来。
        // ⚠️ 这条分支只在「管线还愿意调本 processor」时才有机会执行；
        // 配合上面的 isEnded() 覆写才能真正被走到（见其注释）。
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
        // 丢弃上一段可能残留的输出样本。
        // Sonic.flushStream() 只重置输入侧，**不清 numOutputSamples**（见 Sonic.java），
        // 上一段 EOS 若留下 N 个样本没被取走，它们会在这里存活到下一段，
        // 被下一段第一次 queueInput 一起读出来 ⇒ 段首混进上一段的尾巴（串音）。
        // 旧代码就有这个问题，本次顺手治掉。
        //
        // ⚠️ 用 `readBytesFromStream(maxBytes)`（返回 byte[] 的重载）而不是
        // `replaceOutputBuffer` 那条：后者会把 outputBuffer 字段指向一个新分配的
        // 缓冲区，而 flush() 刚刚才把 outputBuffer 置为 EMPTY_BUFFER，
        // 被替换掉会让 isEnded() 的 `outputBuffer === EMPTY_BUFFER` 判据失效。
        sonic.flushStream()
        val stale = sonic.samplesAvailable()
        if (stale > 0) sonic.readBytesFromStream(stale)
        inputEnded = false
    }

    override fun onQueueEndOfStream() {
        super.onQueueEndOfStream()
        // 只推进 Sonic 内部缓冲，真正的交付交给 getOutput/queueInput 的 drain。
        // 旧实现在这里取输出是取不到的：此刻管线还没开始 drain。
        sonic.flushStream()
        inputEnded = true
    }
}
