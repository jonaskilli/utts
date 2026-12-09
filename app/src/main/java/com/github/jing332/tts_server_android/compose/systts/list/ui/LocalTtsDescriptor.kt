package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.common.utils.StringUtils.limitLength
import com.github.jing332.common.utils.toParamText
import com.github.jing332.tts_server_android.conf.finalAudioParams
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.source.LocalTtsSource
import com.github.jing332.tts_server_android.R

class LocalTtsDescriptor(val context: Context, val systemTts: SystemTtsV2) :
    TtsItemDescriptor<LocalTtsSource>(systemTts.config) {

    override val type: String
        get() = context.getString(R.string.local)

    // 卡片信息行（12-06 五稿）：desc 只放 voice id（限 20 字符，用户定稿），
    // bottom 只放采样率段；两者由 Item 合成一行「采样率 · voice id … 插件名」。
    override val desc: String
        get() {
            // 12-06 曾把参数行整体撤除（当时三层下线）；12-09 恢复三层后参数行放回
            // 独立的 [audioParamsLine]，不再塞进 desc 的 <br>（卡片行是单行 HtmlText，会被截掉）。
            return source.voice.limitLength(20, "…")
        }

    // 卡片参数行：本地 TTS 无插件层，终值 = 配置项层 × 全局层
    override val audioParamsLine: String
        get() {
            val p = finalAudioParams(config.audioParams, null)
            return context.getString(
                R.string.audio_params_final,
                p.speed.toParamText(),
                p.volume.toParamText(),
                p.pitch.toParamText(),
            )
        }


    override val bottom: String
        get() = formatString(context, config.audioFormat)

}