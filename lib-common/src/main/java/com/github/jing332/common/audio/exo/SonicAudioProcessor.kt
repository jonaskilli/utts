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

        // ===== 12-10 根因修：样本数与字节数混用（段首重复 + 段尾砍断的双因）=====
        //
        // `samplesAvailable()` 返回的是**样本数**（Sonic.numOutputSamples），
        // 而 `replaceOutputBuffer(int)` 与 `readBytesFromStream(ByteBuffer, int)` 的第二参
        // 收的都是**字节数**（media3 反编译确认：replaceOutputBuffer 直接
        // `ByteBuffer.allocateDirect(n)`；readBytesFromStream 内部 `maxSamples = maxBytes/(2*ch)`）。
        //
        // 旧写法把样本数当字节数传 ⇒ 缓冲只分到应有的一半、每次只取走一半样本，
        // 剩下的在 Sonic 里越积越多。后果恰好是用户报的两头症状：
        //  · 段首：上一笔残留的旧样本被下一笔最先吐出来 ⇒ 听起来「第一个字读两遍」，
        //    且重复段长度不固定、起点不对齐 100ms 边界（拼接残留，不是整块重发）；
        //  · 段尾：EOS 时 isEnded() 依赖「Sonic 里还有残余」，残余量算错 ⇒ 尾巴没吐完就结束。
        // 乘以声道数×2（16bit）换算成字节。管线此处恒为单声道，仍按 numChannels 通用写。
        val channels = if (::sonic.isInitialized) sonic.getNumChannels().coerceAtLeast(1) else 1
        val bytesPerSample = 2 * channels
        val outSamples = sonic.samplesAvailable()
        val outBytes = outSamples * bytesPerSample
        val outputBuffer = replaceOutputBuffer(outBytes)
        val written = sonic.readBytesFromStream(outputBuffer, outBytes)
        if (written != outBytes) {
            // 取少了说明还有残余（正常不该发生，除非 Sonic 内部状态异常）。留一行日志便于取证，
            // 不抛异常：宁可少一次吐数据，也不能因此让整笔朗读失败。
            android.util.Log.w(
                "SonicProc",
                "readBytesFromStream short: want=$outBytes got=$written samples=$outSamples ch=$channels"
            )
        }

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
            // 同一处单位错（见 queueInput 的注释）：这里也是**样本数**被当**字节数**用。
            // 后果正是段尾砍断：EOS 时只吐出应有残余的一半，另一半永远留在 Sonic 里，
            // 而 isEnded() 又因为 `samplesAvailable() != 0` 一直不肯返回 true，
            // 管线于是「以为还没结束→再问一次→又只吐一半」或直接收尾，用户听到的就是尾巴不全。
            val channels = if (::sonic.isInitialized) sonic.getNumChannels().coerceAtLeast(1) else 1
            val outSamples = sonic.samplesAvailable()
            if (outSamples > 0) {
                val outBytes = outSamples * 2 * channels
                val outputBuffer = replaceOutputBuffer(outBytes)
                sonic.readBytesFromStream(outputBuffer, outBytes)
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
        // 同一处单位错的第三处：`samplesAvailable()` 是样本数，`readBytesFromStream(int)`
        // 收字节数。传样本数当字节数 ⇒ 只丢弃一半残留，剩下的又被下一笔最先吐出来
        // ⇒ 这就是「段首重复」最直接的一条成因（残留跨笔串音）。
        val staleSamples = sonic.samplesAvailable()
        if (staleSamples > 0) {
            val channels = if (::sonic.isInitialized) sonic.getNumChannels().coerceAtLeast(1) else 1
            sonic.readBytesFromStream(staleSamples * 2 * channels)
        }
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
