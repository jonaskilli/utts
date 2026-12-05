package com.github.jing332.tts_server_android.compose.systts.list

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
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
import com.github.jing332.compose.widgets.AppDialog
import com.github.jing332.compose.widgets.LabelSlider
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import com.github.jing332.tts_server_android.service.systts.SystemTtsService
import java.util.Locale

/**
 * 全局音频参数弹窗（12-06 重做）
 *
 * ## 与旧版的区别：只剩两个滑杆，语义完全变了
 *
 * 旧版是「插件 × 配置项 × 全局」三层手调模型里的**全局层**——它调出的值会乘到
 * 每个发音人头上，差异原样保留，所以永远调不齐（用户当年就是被这个折磨）。
 *
 * 新版只有两个**整体调节**，都作用在「均衡拉平之后」：
 * - 整体音量：响度已拉平，这里统一放大/缩小
 * - 整体语速：语速已拉平，这里统一加快/减慢
 *
 * 关键性质：它们对**所有发音人是同一个乘数**，所以拉平后的相等关系保持不变。
 * 这正是用户要的「先拉平，再起调整体」。
 *
 * 音高不再暴露（无拉平需求，也无人报障需要调）。
 *
 * ## 为什么既在 ⋮ 菜单又在设置页
 *
 * 用户 12-06：「主界面三个点全局音频参数菜单（仿照以前），但是这个键你在设置页也加一个」。
 * 听朗读时最自然的动作是点顺手位置的 ⋮ 直接调，不必退到设置页；
 * 设置页那一份让「所有音频相关设置」有个统一归属。两处绑同一份配置，改任一处都生效。
 */
@Composable
fun GlobalAudioParamsDialog(onDismissRequest: () -> Unit) {
    // 草稿制（沿用 09-11 口径）：拖动只改本地草稿，点「确定」才落盘并通知服务，
    // 「取消」可丢弃改动。直接绑 DataSaver 的话拖一下就存盘、无法反悔。
    var volume by remember { mutableFloatStateOf(SystemTtsConfig.volumeUserScale.value) }
    var speed by remember { mutableFloatStateOf(SystemTtsConfig.speedUserScale.value) }

    /** 重置目标 = 1.00（不调节） */
    val resetValue = 1f
    val dirty = volume != resetValue || speed != resetValue

    AppDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.global_audio_params)) },
        content = {
            Column {
                Text(
                    text = stringResource(R.string.global_audio_params_caption),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(14.dp))

                // ── 整体音量 ──
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = stringResource(R.string.global_volume),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = String.format(Locale.US, "%.2f×", volume),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                LabelSlider(
                    value = volume,
                    onValueChange = { volume = (it * 100f).toInt() / 100f },
                    valueRange = 0.3f..2.0f,
                    step = 0.01f,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.global_volume_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(14.dp))

                // ── 整体语速 ──
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = stringResource(R.string.global_speed),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = String.format(Locale.US, "%.2f×", speed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                LabelSlider(
                    value = speed,
                    onValueChange = { speed = (it * 100f).toInt() / 100f },
                    valueRange = 0.6f..1.6f,
                    step = 0.01f,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.global_speed_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        buttons = {
            // 按钮排布与全 app 统一：取消（左）｜ 重置 · 确定（右）
            Row(Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismissRequest) {
                    Text(stringResource(R.string.cancel))
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    enabled = dirty,
                    onClick = {
                        volume = resetValue
                        speed = resetValue
                    }
                ) {
                    Text(stringResource(R.string.reset))
                }
                TextButton(onClick = {
                    SystemTtsConfig.volumeUserScale.value = volume
                    SystemTtsConfig.speedUserScale.value = speed
                    // 通知服务重读配置，使新值对后续朗读立即生效
                    SystemTtsService.notifyUpdateConfig()
                    onDismissRequest()
                }) {
                    Text(stringResource(R.string.confirm))
                }
            }
        },
    )
}
