package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.database.entities.systts.BasicAudioFormat
import com.github.jing332.tts_server_android.R

/**
 * 卡片信息行里采样率部分的取值（12-06 五稿，用户令「标签在右、三行并两行」）：
 *  · 裸 PCM（无需解码）且采样率>0 →「PCM N Hz」——无音频头时配置的采样率就是事实，必须显示，
 *    位置在信息行**最前**（采样率 · 音色ID · 插件名），不夹在 ID 与插件名之间；
 *  · 带音频头（MP3/WAV/Opus 等）→ 空串，信息行里整段不出现。
 *
 * 沿革：二稿把「采样率自动识别」删成空串→卡片缩成两行后右侧按钮撑高、文字挤顶（用户实报）；
 * 三稿（eb3a8f07）恢复该行→用户认为三行排布不和谐，要求「三行并两行、采样率可视情况删除」。
 * 五稿：不再单独成行，改为并入信息行；自动识别的卡（含多数来源）不显示这段。
 *
 * 注：真实采样率只在解码时从音频头解析（DefaultResultProcessor 的 audio format detected），
 * 并不写回配置；多采样率音源逐文件不同，写死一个数反而是假信息——所以只有裸 PCM 才显示。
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
