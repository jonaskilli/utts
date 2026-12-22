package com.github.jing332.common.audio

import android.content.Context
import java.io.InputStream

class AudioPlayer(context: Context) {
    private val exoAudioPlayer = ExoAudioPlayer(context)
    private val pcmAudioPlayer = PcmAudioPlayer()

    /**
     * 试听 PCM 域增益是否非单位值（12-06）。真朗读链的音量增益做在 PCM 域、可 >1 倍；
     * 而本类的裸 PCM 直通路径走 AudioTrack、**不经过任何处理器**，一旦增益非 1 就必须
     * 改走 Exo（处理器链）才拿得到放大。为 true 时禁止直通。
     */
    private var pcmGainActive = false

    /**
     * 设置试听的 PCM 域增益（须在 [play] 之前）。转发给 [ExoAudioPlayer]，并记下是否存在
     * 非单位增益——存在则裸 PCM 不再走 AudioTrack 直通，确保与真朗读链同源。
     */
    /** 试听测速：清空采样统计，须在 [play] 之前调用（12-22） */
    fun resetSpeedSampling() = exoAudioPlayer.resetSpeedSampling()

    /** 试听测速：本次播放的活跃帧总时长（秒），须在 [play] 返回后调用（12-22） */
    fun sampledActiveSeconds() = exoAudioPlayer.sampledActiveSeconds()

    fun setPcmGain(loudnessGain: Float, outputVolume: Float) {
        pcmGainActive = kotlin.math.abs(loudnessGain - 1f) > 0.001f ||
                kotlin.math.abs(outputVolume - 1f) > 0.001f
        exoAudioPlayer.setPcmGain(loudnessGain, outputVolume)
    }

    suspend fun play(inputStream: InputStream, sampleRate: Int) {
        pcmAudioPlayer.play(inputStream, sampleRate)
    }

    /**
     * 播放裸 PCM(单声道16bit)。带音频参数时包 WAV 头经 Exo 播放
     * (Exo 原生支持 speed/volume/pitch，与朗读管线一致)；
     * 参数全为默认值且无 PCM 域增益时直通 AudioTrack，行为与原实现相同。
     */
    suspend fun play(
        bytes: ByteArray,
        sampleRate: Int,
        speed: Float = 1f,
        volume: Float = 1f,
        pitch: Float = 1f,
    ) {
        if (speed == 1f && volume == 1f && pitch == 1f && !pcmGainActive) {
            pcmAudioPlayer.play(bytes, sampleRate)
            return
        }
        val wav = AudioUtils.createWavHeader(sampleRate, 1, 16, bytes.size) + bytes
        exoAudioPlayer.play(wav, speed, volume, pitch)
    }

    suspend fun play(inputStream: InputStream) {
        exoAudioPlayer.play(inputStream)
    }

    suspend fun play(bytes: ByteArray, speed: Float = 1f, volume: Float = 1f, pitch: Float = 1f) {
        exoAudioPlayer.play(bytes, speed, volume, pitch)
    }

    fun stop() {
        exoAudioPlayer.stop()
        pcmAudioPlayer.stop()
    }

    fun release() {
        exoAudioPlayer.release()
        pcmAudioPlayer.release()
    }
}