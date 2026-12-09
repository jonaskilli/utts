package com.github.jing332.tts_server_android.compose.systts.list.ui.widgets

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SmartDisplay
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.systts.list.BasicAudioParamsDialog
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.jing332.database.entities.systts.v1.tts.PlayerParams
import com.github.jing332.common.utils.longToast

/**
 * ⚠️ **死代码（12-09 复核 r3 实测）**：全仓 `InternalPlayerDialog` 有 2 个定义、
 * **0 个调用点**；它写的 `inAppPlaySpeed/Volume/Pitch` 也没有任何读侧。
 * ⇒ 别再把它算进「音频参数入口」清点（那会让「6 处入口全找回」变成假的）。
 * 真要做「App 内播放的语速/音量/音高」，先补播放器读侧再接入口。
 */
@Composable
fun InternalPlayerDialog(
    onDismissRequest: () -> Unit, params: PlayerParams,
    onParamsChange: (PlayerParams) -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        if (!SysTtsConfig.isInAppPlayAudio)
            context.longToast(R.string.built_in_player_not_enabled)
    }

    BasicAudioParamsDialog(
        title = {
            Row(Modifier.padding(bottom = 8.dp)) {
                Icon(imageVector = Icons.Default.SmartDisplay, contentDescription = null)
                Text(stringResource(id = R.string.internal_player))
            }
        },

        onDismissRequest = onDismissRequest,
        speed = params.rate,
        onSpeedChange = { onParamsChange(params.copy(rate = it)) },

        volumeRange = 0.1f..1f,
        volume = params.volume,
        onVolumeChange = { onParamsChange(params.copy(volume = it)) },

        pitch = params.pitch,
        onPitchChange = { onParamsChange(params.copy(pitch = it)) },

        onReset = {
            onParamsChange(params.copy(rate = 1f, volume = 1f, pitch = 1f))
        }
    )
}