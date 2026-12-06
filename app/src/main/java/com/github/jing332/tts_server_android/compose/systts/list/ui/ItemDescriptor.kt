package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.database.entities.systts.BasicAudioFormat
import com.github.jing332.tts_server_android.R

/**
 * 卡片**第三行**的格式串（12-07 恢复三行，用户令「补回去」）：
 *  · 裸 PCM（无需解码）且采样率>0 →「PCM N Hz」——无音频头时配置的采样率就是事实，必须显示；
 *  · 带音频头（MP3/WAV/Opus 等）→「采样率自动识别」。
 *
 * 沿革（这一行被删了又回，中间踩过两次坑，勿再轻率删）：
 *  · 12-06 二稿把带音频头时的这句删成空串（理由：每卡都一样、零信息）→ 卡片从三行缩成两行后，
 *    高度改由右侧按钮列撑住，文字全挤在顶部、底部空出一块，排布反而更乱（用户实报）。
 *    当天下午三稿（eb3a8f07）恢复该行。
 *  · 12-06 五稿又并入信息行（用户令「三行并两行、采样率可视情况删除」）。
 *  · 12-07 用户给原版截图（原型是三行）并报「卡片内字号相对过大」——查 eb3a8f07 的记录，
 *    根因就是**卡片被右侧按钮列撑高、字数没变**导致比例失衡；用户令「补回去」恢复第三行。
 *
 * 注：不显示具体数值，因为真实采样率只在解码时从音频头解析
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
