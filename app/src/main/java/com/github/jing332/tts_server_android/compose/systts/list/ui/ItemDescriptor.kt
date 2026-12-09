package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.database.entities.systts.BasicAudioFormat
import com.github.jing332.tts_server_android.R

/**
 * 卡片第三行（采样率行）的取值（12-07 用户令「采样率改回来」——回到改版前口径）：
 *  · 裸 PCM（无需解码）且采样率>0 →「PCM N Hz」——无音频头时配置的采样率就是事实，必须显示；
 *  · 带音频头（MP3/WAV/Opus 等）→「采样率自动识别」。
 *
 * 沿革（勿再轻率删这行）：12-06 二稿删成空串→卡片缩两行、右侧按钮撑高文字挤顶（用户实报）；
 * 三稿（eb3a8f07）恢复→用户嫌三行不和谐；五稿并入信息行；12-07 用户明确「还是得用以前那种
 * 方式……采样率改回来吧」——恢复独立第三行，与改版前一致。
 *
 * 注：真实采样率只在解码时从音频头解析（DefaultResultProcessor 的 audio format detected），
 * 并不写回配置；多采样率音源逐文件不同，写死一个数反而是假信息——所以只对裸 PCM 显示具体值，
 * 其余给出「采样率自动识别」这一事实性说明。
 */
internal fun formatString(context: Context, format: BasicAudioFormat): String {
    return if (!format.isNeedDecode && format.sampleRate > 0)
        context.getString(R.string.systts_pcm_format, format.sampleRate)
    else
        context.getString(R.string.systts_auto_detect_audio_format)
}

abstract class ItemDescriptor {
    open val name: String = "name"
    open val desc: String = "desc"
    open val bottom: String = "bottom"
    open val type: String = "type"
    open val tagName: String = "tag"
    open val standby: Boolean = false

    /**
     * 卡片参数行「最终：语速x，音量y，音高z」——三层（配置项×插件×全局）乘积，
     * 与音频参数弹窗终值行、日志参数段同一口径（12-09 恢复三层时补回）。
     * 空串 = 这张卡片不显示参数行（BGM 等不参与三层的配置）。
     */
    open val audioParamsLine: String = ""
}
