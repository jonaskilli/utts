package com.github.jing332.tts_server_android.compose.systts.list

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.jing332.common.utils.toScale
import com.github.jing332.compose.widgets.AppDialog
import com.github.jing332.compose.widgets.LabelSlider
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import com.github.jing332.tts_server_android.service.systts.SystemTtsService

/**
 * 全局音频参数弹窗（12-06 重做：**样式照旧、功能全新**）
 *
 * ## 样式
 *
 * 沿用原来的 `BasicAudioParamsDialog` 观感：左侧「语速：1.00」这样的标签+数值，
 * 一行一根滑杆，两侧 −/+ 按钮，底部「取消 ｜ 重置 · 应用」。
 * 用户 12-06 明确「你要恢复以前，只是功能变了，另外没有音高」——
 * 所以视觉几乎不动，只去掉音高那一行。
 *
 * ## 功能（这才是真变的地方）
 *
 * 旧版是「插件 × 配置项 × 全局」三层手调模型里的**全局层**——它调出的值会乘到
 * 每个发音人头上，差异原样保留，所以永远调不齐（用户当年就是被这个折磨）。
 *
 * 新版只有两个**整体调节**，都作用在「均衡拉平之后」：
 * - 整体音量（volumeUserScale）：响度已拉平，这里统一放大/缩小
 * - 整体语速（speedUserScale）：语速已拉平，这里统一加快/减慢
 *
 * 关键性质：它们对**所有发音人是同一个乘数**，所以拉平后的相等关系保持不变。
 * 这正是用户要的「先拉平，再起调整体」。
 *
 * 音高不再暴露（无拉平需求，也无人报障需要调）。
 *
 * ## 为什么既在 ⋮ 菜单又在设置页
 *
 * 用户 12-06：「主界面三个点全局音频参数菜单（仿照以前），但是这个键你在设置页也加一个」。
 * 两处绑同一份配置，改任一处都生效。
 */
@Composable
fun GlobalAudioParamsDialog(onDismissRequest: () -> Unit) {
    // 草稿制（沿用 09-11 口径）：拖动只改本地草稿，点「应用」才落盘并通知服务，
    // 「取消」可丢弃改动。直接绑 DataSaver 的话拖一下就存盘、无法反悔。
    var volume by remember { mutableFloatStateOf(SystemTtsConfig.volumeUserScale.value) }
    var speed by remember { mutableFloatStateOf(SystemTtsConfig.speedUserScale.value) }

    /** 重置目标 = 1.00（不调节） */
    val resetValue = 1f

    AppDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.global_audio_params)) },
        content = {
            // 滑条 −/+ 贴边太挤（09-09 定调，与旧弹窗同款）：内容水平 +4dp
            Column(Modifier.padding(horizontal = 4.dp)) {
                // ── 整体语速（旧弹窗里语速排第一）──
                LabelSlider(
                    value = speed,
                    onValueChange = { speed = it.toScale(2) },
                    valueRange = 0.6f..1.6f,
                    step = 0.05f,
                    buttonLongSteps = 0.05f,
                    text = stringResource(
                        id = R.string.label_speech_rate,
                        "%.2f".format(speed)
                    )
                )

                // ── 整体音量 ──
                LabelSlider(
                    value = volume,
                    onValueChange = { volume = it.toScale(2) },
                    valueRange = 0.3f..2.0f,
                    step = 0.05f,
                    buttonLongSteps = 0.05f,
                    text = stringResource(
                        id = R.string.label_speech_volume,
                        "%.2f".format(volume)
                    )
                )

                // 音高那一行已按用户令去掉（12-06「另外没有音高」）
            }
        },
        buttons = {
            // 与旧弹窗完全同款（12-06 用户令「你要恢复以前」）：
            // 取消（左）｜ 重置 · 应用（右），用 Spacer 把两侧分开。
            Row(Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismissRequest) {
                    Text(stringResource(R.string.cancel))
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    enabled = speed != resetValue || volume != resetValue,
                    onClick = {
                        speed = resetValue
                        volume = resetValue
                    }
                ) {
                    Text(stringResource(R.string.reset))
                }
                TextButton(onClick = {
                    SystemTtsConfig.speedUserScale.value = speed
                    SystemTtsConfig.volumeUserScale.value = volume
                    // 与旧弹窗同口径：点应用即通知服务生效（不再等弹窗关闭）
                    SystemTtsService.notifyUpdateConfig()
                    onDismissRequest()
                }) {
                    Text(stringResource(R.string.audio_params_apply))
                }
            }
        },
    )
}
