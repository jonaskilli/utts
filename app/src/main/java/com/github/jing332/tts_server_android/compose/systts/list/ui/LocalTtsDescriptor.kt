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

    // 卡片行2=voice id(限一行,超20字符截断防换行,用户定稿)，行3=参数行。
    // 参数行（用户 09-10 定稿 B 案）与插件卡片**完全统一**：「最终：」前缀 + 全角逗号分隔 +
    // 不加粗 + 按实际精度（1.00→1.0、0.97→0.97），三维恒显，撤除原「管道分隔+数字加粗」。
    // 本地 TTS 无插件层，终值 = 本条 × 全局（与 resolveTtsPlayback 同款：FOLLOW=0f 视为 1f）。
    override val desc: String
        get() {
            // 12-06 重构：三层手调模型作废，卡片不再显示「配置×插件×全局」乘积——
            // 那三层已无任何消费方（resolveTtsPlayback 恒返回默认值），显示乘积会误导用户
            // 以为「最终：语速1.00」就是实际效果，而真实语速/音量由统一层按发音人各自补偿。
            // 改为一句话说明，指向真正决定效果的地方。
            val paramsLine = context.getString(R.string.audio_params_unified_note)

            return source.voice.limitLength(20, "…") + "<br>$paramsLine"
        }


    override val bottom: String
        get() = formatString(context, config.audioFormat)

}