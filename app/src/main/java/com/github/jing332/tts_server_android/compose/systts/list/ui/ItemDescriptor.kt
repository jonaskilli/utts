package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.database.entities.systts.BasicAudioFormat
import com.github.jing332.tts_server_android.R

/**
 * 卡片第三行的格式串：
 *  · 裸 PCM（无需解码）且采样率>0 →「PCM N Hz」——无音频头时配置的采样率就是事实，必须显示；
 *  · 带音频头（MP3/WAV/Opus 等）→「采样率自动识别」。
 *
 * ⚠️ 12-06 三稿（用户令「恢复老方式，把采样率自动识别这行字放上去就行」）：
 * 二稿曾把带音频头时的这句删成空串（理由：每张卡都一样、零信息，也省一行高度）。
 * 实机结果相反——卡片从三行缩成两行后，高度改由右侧按钮列撑住，文字全挤在顶部、
 * 底部空出一块，排布反而更乱。恢复该行后卡片回到三行自然高度，与原排版一致。
 *
 * 注：这句不显示具体数值，因为真实采样率只在解码时从音频头解析
 * （DefaultResultProcessor 的 audio format detected），并不写回配置；
 * 且多采样率音源（本地音效等）逐文件不同，写死一个数反而是假信息。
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
}
