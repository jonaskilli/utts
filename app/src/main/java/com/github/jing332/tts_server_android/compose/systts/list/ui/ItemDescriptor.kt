package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.database.entities.systts.BasicAudioFormat
import com.github.jing332.tts_server_android.R

/**
 * 卡片格式串（两分支）：
 * 裸 PCM（无需解码）且采样率>0 →「PCM N Hz」（无音频头，声明值即事实，必须显示）；
 * 带音频头（MP3/WAV/Opus 等）→ **空串**（12-06 二稿改）。
 *
 * 原来带音频头时显示「采样率自动识别」，但这句话对每张走音频头的卡片都完全一样、
 * 不含任何该卡片特有的信息，而卡片第三行本来就窄。用户 12-06 令「卡片不要留那些说明」，
 * 同一批把这种零信息文案一并撤掉：返回空串，由 Item.kt 跳过渲染，省下一行高度。
 * ⚠️ 只有**不需要解码**的裸 PCM 才显示「PCM N Hz」（那是真信息：无音频头时配置的采样率就是事实）。
 */
internal fun formatString(context: Context, format: BasicAudioFormat): String {
    return if (!format.isNeedDecode && format.sampleRate > 0)
        context.getString(R.string.systts_pcm_format, format.sampleRate)
    else
        ""
}

abstract class ItemDescriptor {
    open val name: String = "name"
    open val desc: String = "desc"
    open val bottom: String = "bottom"
    open val type: String = "type"
    open val tagName: String = "tag"
    open val standby: Boolean = false
}
