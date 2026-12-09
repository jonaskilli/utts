package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.common.utils.toParamText
import com.github.jing332.database.entities.systts.AudioParams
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

/**
 * 卡片参数行「最终：语速x，音量y，音高z」——**三项恒全写**（12-10 用户令，先否了去前缀、
 * 后否了省略 1.0；字号 12sp→11sp 是 12-10 二次定稿，见下宽度账）。
 *
 * 与音频参数弹窗终值行、日志参数段、试听弹窗同一口径：配置项层 × 插件层 × 全局层，
 * 全角逗号分隔、不加粗、按实际精度（1.00→1.0、0.97→0.97）。
 *
 * ⚠️ 这里刻意**不做**「1.0 省略」：试听弹窗（AuditionDialog）只列 ≠1 的项那是弹窗的取舍，
 * 卡片要的是「三维实际生效值」，用户要能一眼看到某一维确实是 1.0。别再套用弹窗口径。
 *
 * 宽度：360dp 屏（真机 1260px ÷ 密度 3.5、fontScale 1.12）下参数行拿整宽 292dp。
 * 12sp 时「语速1.05」实测 210.9dp，会压到 🎧（图标块 204dp 起、视觉 208dp 起）⇒ 12-10 二次定稿降 11sp：
 * 同一串 193.4dp、留 10.6dp；最坏三项全两位小数 207.1dp，仍不触图标视觉左缘 208dp。
 * 不截断，这是用户拍板的取舍。
 */
internal fun audioParamsLine(context: Context, p: AudioParams): String =
    context.getString(
        R.string.audio_params_final,
        p.speed.toParamText(),
        p.volume.toParamText(),
        p.pitch.toParamText(),
    )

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
