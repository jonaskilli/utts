package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.common.utils.StringUtils.limitLength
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
            // 12-06 重构：三层手调模型作废，卡片不再显示「配置×插件×全局」乘积。
            // 12-06 二稿（用户令）：连那句「语速与音量已自动统一」说明也撤除（同 PluginDescriptor），
            // 只留 voice id。
            return source.voice.limitLength(20, "…")
        }


    override val bottom: String
        get() = formatString(context, config.audioFormat)

}