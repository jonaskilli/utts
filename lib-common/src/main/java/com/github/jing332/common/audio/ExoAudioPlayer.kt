package com.github.jing332.common.audio

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.FloatRange
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.MediaSource
import com.drake.net.utils.runMain
import com.github.jing332.common.audio.ExoPlayerHelper.createMediaSourceFromByteArray
import com.github.jing332.common.audio.ExoPlayerHelper.createMediaSourceFromInputStream
import com.github.jing332.common.audio.exo.LoudnessAudioProcessor
import com.github.jing332.common.audio.exo.SpeedSamplingAudioProcessor
import com.github.jing332.common.audio.exo.OutputVolumeAudioProcessor
import kotlinx.coroutines.*
import java.io.InputStream
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException


class ExoAudioPlayer(val context: Context) {
    companion object {
        const val TAG = "AudioPlayer"

        const val MSG_STATE_ENDED = "MSG_STATE_ENDED"
        const val MSG_PLAYER_ERROR = "MSG_PLAYER_ERROR"
    }

    // @Volatile：协程线程写、主线程(播放器回调)读；先于 prepare 赋值是硬性时序要求，见 playInternal
    @Volatile
    private var mContinuation: Continuation<Unit>? = null

    /**
     * 试听专用 PCM 域增益（12-06 用户令「试听与朗读真同源」）。
     *
     * ## 为什么必须放在 PCM 域，而不是 [ExoPlayer.setVolume]
     *
     * [ExoPlayer.setVolume] 的取值范围被硬约束在 0.0~1.0，**只能衰减、不能放大**。
     * 而真朗读链的音量增益做在 PCM 域（[LoudnessAudioProcessor] 响度均衡最高 3x、
     * [OutputVolumeAudioProcessor] 总音量最高 2x），两者叠加可达 6x。
     * 于是出现「试听里调大音量没反应、朗读里却变响了」——用户拿试听判断统一效果时被误导。
     *
     * 修法：把这两个处理器直接装进 ExoPlayer 的 AudioSink 处理链，让试听走与真朗读
     * **完全同一套处理器类**（同源），把增益做在采样本身上，从而能 >1 倍放大。
     * 只有试听链路用它；真朗读链路（[com.github.jing332.tts.DefaultResultProcessor]）
     * 自建管线，与本类无关，互不影响。
     *
     * ## 与真朗读链仍存在的两处细微差异（如实记录，勿误以为逐比特一致）
     *
     * 1. **顺序**：本类的处理链由 media3 `DefaultAudioProcessorChain` 组装，顺序为
     *    [响度增益 → 总音量 → 静音跳过 → Sonic]。真链是 [Speed采样 → 静音跳过 → Sonic →
     *    响度采样 → 响度增益 → 总音量 → 重采样]，即 Sonic(变速) 在增益**之前**。
     *    增益是线性乘性、变速是时域重采样，二者可交换；LoudnessAudioProcessor 的 tanh
     *    软限幅只在峰值 >0.92 时介入，故顺序差异对正常 TTS 音频（峰值远低于 0.92）不可闻。
     *    要彻底一致需自定义 AudioProcessorChain 手动把 Sonic 提前，复杂度和回归风险高，
     *    收益仅限峰值极端的边缘音频，故暂不做。
     * 2. **gain=1 时**：真链用 `needsLoudness = gain != 1f` 决定是否挂 LoudnessAudioProcessor，
     *    gain==1 时**根本不挂**、不做软限幅；本类的处理器常驻链中（isActive 恒 true），
     *    gain==1 时仍会逐样本过一遍（乘 1 + 软限幅）。同样只在峰值 >0.92 时有极小差异。
     *
     * 结论：核心诉求（试听能听到放大后的真实音量）已达成；上述两处差异只在极端峰值音频上
     * 有理论差异，正常朗读音频不可闻。
     */
    /**
     * 语速采样（12-22）：试听链也接线的原因——正式朗读在 DefaultResultProcessor
     * 里学语速，试听走的是本类，原先不经过任何测量 ⇒ 用户配角色试听时那几下
     * 白白出声，正式朗读前几段仍要重新学。挂上后可在试听播完读一次 activeSeconds，
     * 把「配角色」变成一次提前标定。
     *
     * 纯旁路：统计后原样透传，不改音频一个字节（见 SpeedSamplingAudioProcessor.queueInput）。
     */
    private val speedSamplingProcessor = SpeedSamplingAudioProcessor()
    private val loudnessAudioProcessor = LoudnessAudioProcessor()
    private val outputVolumeAudioProcessor = OutputVolumeAudioProcessor()

    /**
     * 设置试听的 PCM 域增益，须在 [play] 之前调用（下一次 play 生效）。
     *
     * [loudnessGain] 响度均衡增益（会被 [LoudnessAudioProcessor] 夹到 0.35~3.0）；
     * [outputVolume] 用户总音量（会被 [OutputVolumeAudioProcessor] 夹到 0.05~2.0）。
     * 传 1.0 表示不处理，与真朗读链口径一致。
     */
    /** 清空语速采样统计（每次试听播放前调用） */
    fun resetSpeedSampling() = speedSamplingProcessor.resetStats()

    /**
     * 本次播放的「活跃帧总时长」（秒）。口径与正式朗读链一致：
     * 只算有声帧、扣掉气口与首尾静音垫，不含标点停顿。
     * [sampleRate] 传**原始采样率**（本链此时尚未重采样）。
     */
    fun sampledActiveSeconds(): Float = speedSamplingProcessor.activeSeconds()

    fun setPcmGain(loudnessGain: Float, outputVolume: Float) {
        loudnessAudioProcessor.setGain(loudnessGain)
        outputVolumeAudioProcessor.setVolume(outputVolume)
    }

    // 具名 lazy 委托：release() 需判断「是否创建过」以跳过无谓的 ExoPlayer 创建/销毁。
    // ⚠ 不能写 `::exoPlayer.isInitialized`——`.isInitialized` 仅对 lateinit 属性合法，
    // 对 by lazy 委托属性会编译报错「This declaration can only be called on a reference to a
    // 'lateinit' property」（10-05 CI run 37272852119 实锤）。改用 Lazy 自身的 isInitialized()。
    private val exoPlayerDelegate = lazy {
        // 自定义 renderersFactory：把上面两个增益处理器装进 AudioSink 处理链。
        // setAudioProcessors 内部会包成 DefaultAudioProcessorChain（自动附带 SilenceSkipping
        // 与 Sonic，语速/音高仍由 PlaybackParameters 驱动 Sonic 生效，行为不变）。
        val renderersFactory = object : DefaultRenderersFactory(context) {
            @OptIn(UnstableApi::class)
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink? {
                return DefaultAudioSink.Builder(context)
                    .setAudioProcessors(
                        arrayOf<AudioProcessor>(
                            speedSamplingProcessor, loudnessAudioProcessor, outputVolumeAudioProcessor
                        )
                    )
                    // 强制 16bit：两个处理器都只接受 PCM_16BIT（其他编码会抛
                    // UnhandledAudioFormatException），关掉 float 输出确保走整数路径
                    .setEnableFloatOutput(false)
                    // 语速/音高一律交给处理链里的 Sonic（与真朗读链同款 PCM 域变速），
                    // 不走 AudioTrack 原生 playbackParams，避免两套变速叠加
                    .setEnableAudioTrackPlaybackParams(false)
                    .build()
            }
        }
        ExoPlayer.Builder(context, renderersFactory).build().apply {
            playWhenReady = true
            addListener(object : Player.Listener {
                @SuppressLint("SwitchIntDef")
                override fun onPlaybackStateChanged(playbackState: Int) {
                    when (playbackState) {
                        ExoPlayer.STATE_ENDED -> {
                            mContinuation?.resume(Unit)
                            mContinuation = null
                        }
                    }

                    super.onPlaybackStateChanged(playbackState)
                }

                override fun onPlayerError(error: PlaybackException) {
                    super.onPlayerError(error)
                    mContinuation?.resumeWithException(error)
                    mContinuation = null
                }
            })
        }
    }
    private val exoPlayer by exoPlayerDelegate

    suspend fun play(audio: InputStream, speed: Float = 1f, volume: Float = 1f, pitch: Float = 1f) {
        playInternal(createMediaSourceFromInputStream(context, audio), speed, volume, pitch)
    }

    suspend fun play(audio: ByteArray, speed: Float = 1f, volume: Float = 1f, pitch: Float = 1f) {
        if (audio.isNotEmpty())
            playInternal(createMediaSourceFromByteArray(context, audio), speed, volume, pitch)
    }

    @SuppressLint("UnsafeOptInUsageError")
    private suspend fun playInternal(
        mediaSource: MediaSource,
        speed: Float = 1f,
        @FloatRange(from = 0.0, to = 1.0) volume: Float = 1f,
        pitch: Float = 1f,
    ) = suspendCancellableCoroutine<Unit> { continuation ->
        // 必须先挂 continuation 再 prepare（用户 09-09：试听结束后按钮不复位的根因）——
        // 原实现先 prepare 后赋值，短音频可能在赋值前就到 STATE_ENDED，resume 落空，
        // 调用方协程永久挂起（朗读/试听等所有等待播完的链路都会卡死）
        mContinuation = continuation
        continuation.invokeOnCancellation {
            mContinuation = null
            runMain { exoPlayer.stop() }
        }
        runMain {
            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.playbackParameters =
                PlaybackParameters(speed, pitch)
            exoPlayer.volume = volume
            exoPlayer.prepare()
        }
    }

    fun stop() {
        // 取消 continuation 即停声+给等待方解挂；无等待方时天然什么都不发生（不触碰 lazy exoPlayer）
        mContinuation?.context?.cancel()
    }

    fun release() {
        // 取消 continuation 廉价且空安全，无条件执行（保证等待方解挂）
        mContinuation?.context?.cancel()
        // 未创建过就跳过（10-05 性能修：`exoPlayer by lazy` 会在 release 时先创建再销毁——
        // 角色面板试听走纯 PCM 路径从不碰 Exo，每会话却都白烧一次 ExoPlayer 创建/销毁）。
        // 用委托自身的 isInitialized()（对 by lazy 合法），勿写成 ::exoPlayer.isInitialized。
        if (exoPlayerDelegate.isInitialized()) exoPlayer.release()
    }

}