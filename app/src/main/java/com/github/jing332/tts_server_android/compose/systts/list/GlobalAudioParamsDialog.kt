package com.github.jing332.tts_server_android.compose.systts.list

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.github.jing332.tts.SpeakerRateComposer
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.conf.coerceToRateRange
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.jing332.tts_server_android.service.systts.SystemTtsService

/**
 * 全局音频参数弹窗 = 三层模型里的**全局层**（12-09 随三层恢复，形态照 12-06 改版前原样）。
 *
 * ## 这是什么
 *
 * 「插件 × 配置项 × 全局」三层里最外层，乘在每个发音人头上。语速/音量/音高三维俱全，
 * 与配置项音频参数弹窗、编辑页音频参数区、批量配置页里的「全局」段是**同一份配置**。
 *
 * ## 为什么 12-06 曾变成两条滑杆
 *
 * 12-06 三层整体下线时，本弹窗被改成「拉平之后的整体调节」两条滑杆（整体语速/整体音量），
 * 音高不再暴露。12-09 用户令恢复三层后，若仍留两滑杆就会出现两处口径分裂：
 * 三层弹窗的「全局」段能调音高、这里不能；范围一个是 0.1~3、一个是 0.6~1.6 / 0.3~2.0。
 * 故恢复成原版三条滑杆（0.1~3，与三层滑杆同一区间）。
 *
 * ## 字段口径（关键，别接错）
 *
 * - 语速 → `speedUserScale`：它在语速拉平增益**之后**相乘（用户 12-09 令「改到拉平之后」）；
 * - 音量 → `volumeUserScale`：响度增益之后相乘，上限由 OutputVolumeAudioProcessor 夹到 2.0；
 * - 音高 → `audioParamsPitch`：由 SpeakerGlobalPitchTrim 注入给 SpeakerRateComposer。
 *
 * 旧的 `audioParamsSpeed/Volume` 已无消费方（只在启动清理器里被归 1.0），本弹窗不再读写它们，
 * 否则会出现「两处都能调全局语速、只有一处生效」。
 *
 * ## 两处入口
 *
 * 主页 ⋮ 菜单与设置页「全局音频参数」行共用本弹窗，改任一处都生效（用户 12-06 指定设置页也加一个）。
 */
@Composable
fun GlobalAudioParamsDialog(onDismissRequest: () -> Unit) {
    // 草稿制（沿用 09-11 口径）：拖动只改本地草稿，点「应用」才落盘并通知服务，
    // 「取消」可丢弃改动。直接绑 DataSaver 的话拖一下就存盘、无法反悔。
    var speed by remember { mutableFloatStateOf(SysTtsConfig.speedUserScale.coerceToRateRange()) }
    var volume by remember { mutableFloatStateOf(SysTtsConfig.volumeUserScale.coerceToRateRange()) }
    var pitch by remember { mutableFloatStateOf(SysTtsConfig.audioParamsPitch.coerceToRateRange()) }

    BasicAudioParamsDialog(
        title = { Text(stringResource(id = R.string.audio_params_settings)) },
        onDismissRequest = onDismissRequest,

        // 重置目标=1.0（跟随），全 1.0 时重置键置灰
        resetValue = 1f,
        // 范围 = 手动层实际生效区间（装配处只夹手动层，拉平倍率不夹；12-23），与三层弹窗/插件弹窗同一份常量，
        // 不再出现「拖到 2.5 没反应」的死区（12-10 用户令）。
        speedRange = SpeakerRateComposer.MIN_RATE..SpeakerRateComposer.MAX_RATE,
        speed = speed,
        onSpeedChange = { speed = it },

        volumeRange = SpeakerRateComposer.MIN_RATE..SpeakerRateComposer.MAX_RATE,
        volume = volume,
        onVolumeChange = { volume = it },

        pitchRange = SpeakerRateComposer.MIN_RATE..SpeakerRateComposer.MAX_RATE,
        pitch = pitch,
        onPitchChange = { pitch = it },

        onReset = {
            speed = 1f
            volume = 1f
            pitch = 1f
        },
        buttons = {
            // 按钮排布与插件弹窗统一：取消（左）｜ 重置 · 应用（右）
            Row(Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismissRequest) {
                    Text(stringResource(R.string.cancel))
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    speed = 1f
                    volume = 1f
                    pitch = 1f
                }) {
                    Text(stringResource(R.string.reset))
                }
                TextButton(onClick = {
                    SysTtsConfig.speedUserScale = speed
                    SysTtsConfig.volumeUserScale = volume
                    SysTtsConfig.audioParamsPitch = pitch
                    // 与插件弹窗同口径：点应用即通知服务生效（不再等弹窗关闭）
                    SystemTtsService.notifyUpdateConfig()
                    onDismissRequest()
                }) {
                    Text(stringResource(R.string.audio_params_apply))
                }
            }
        }
    )
}
