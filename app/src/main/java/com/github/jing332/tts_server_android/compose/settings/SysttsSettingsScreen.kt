package com.github.jing332.tts_server_android.compose.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.StackedLineChart
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastRoundToInt
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.github.jing332.compose.widgets.AppDialog
import com.github.jing332.compose.widgets.LabelSlider
import com.github.jing332.compose.widgets.TextFieldDialog
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.conf.AppConfig
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import com.github.jing332.tts_server_android.compose.systts.list.GlobalAudioParamsDialog
import com.github.jing332.tts_server_android.compose.theme.neutralSwitchUncheckedTrackColor
import com.github.jing332.tts.loudness.SpeakerLoudnessManager
import com.github.jing332.tts.speed.SpeakerSpeedManager
import com.github.jing332.tts.synthesizer.AbstractMixSynthesizer

/**
 * 本文件负责的两个区（10-05 用户令：稳定性不再是"页面内折叠"，改为设置页上的一个入口行，
 * 点开是一个独立子页）——故按 [part] 二选一渲染：
 * - [Loudness] 朗读与播放：留在设置主页，带分区标题
 * - [Stability] 稳定性：子页形态，标题由子页顶栏承担，卡内不再出标题也不折叠
 */
internal enum class SysttsSettingsPart { Loudness, Stability }

@Composable
internal fun ColumnScope.SysttsSettingsScreen(
    search: SettingsSearch,
    part: SysttsSettingsPart = SysttsSettingsPart.Loudness,
) {
    if (part == SysttsSettingsPart.Loudness) {
    SettingsGroup(title = { Text("朗读与播放") }, show = !search.active()) {
    var loudnessEnabled by remember { SystemTtsConfig.isLoudnessEnabled }
    // 已学习发音人数：**必须随页面恢复刷新**。
    // 12-06 用户报「一直显示 240，感觉没变动」——除了旧版 MAX_STATS=240 撞上限这个真因外，
    // 显示层还有个独立毛病：以前是 `remember { mutableIntStateOf(...) }` 无 key，
    // 整页只在本 Composable **首次组合**时读一次。而边听边学时数据一直在后台变，
    // 用户停在设置页看到的永远是进来那一刻的旧值（旧值还可能正好是 240，更坐实"不刷新"）。
    // 做法照抄 EnabledCountBadge.kt 的 AutoEnabledCountBadge：ON_RESUME 时 reloadKey++ 重读。
    // 不用 LaunchedEffect(Unit)：它同样只在首次组合跑一次，解决不了这个问题。
    var learnedReloadKey by remember { mutableIntStateOf(0) }
    var learnedFirstResume by remember { mutableStateOf(true) }
    val learnedLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(learnedLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (learnedFirstResume) learnedFirstResume = false else learnedReloadKey++
            }
        }
        learnedLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { learnedLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var learnedCount by remember(learnedReloadKey) {
        mutableIntStateOf(SpeakerLoudnessManager.learnedSpeakerCount())
    }

    // 语速学习计数：复用同一个 learnedReloadKey 与 observer，不重复注册
    var speedLearnedCount by remember(learnedReloadKey) {
        mutableIntStateOf(SpeakerSpeedManager.learnedSpeakerCount())
    }

    // 整体调节入口（12-06 方案 A）：放在「朗读与播放」**第一项**（用户令「这个要放朗读与播放第一个」）。
    // 与 ⋮ 菜单打开的是同一个弹窗、同一份配置：听朗读时用 ⋮ 就近调，
    // 在设置页时也不用退出去，两处等价。
    var showGlobalAudioParams by remember { mutableStateOf(false) }
    if (showGlobalAudioParams) {
        GlobalAudioParamsDialog { showGlobalAudioParams = false }
    }
    SettingItem(search, "全局", "音频参数", "整体", "调节", "音量", "语速") {
        BasePreferenceWidget(
            onClick = { showGlobalAudioParams = true },
            icon = { Icon(Icons.Default.Speed, null) },
            title = { Text(stringResource(R.string.global_audio_params)) },
            subTitle = { Text(stringResource(R.string.global_audio_params_entry_summary)) },
        )
    }

    // ===== 音量 / 语速统一（12-21 用户令：把原先 6 行收成各自一行）=====
    // 沿用「检测尾音」的模式：开关在行右侧（点了就地开/关），点整行打开弹窗改
    // 目标值 + 重置学习数据；不再把「统一到」「重置学习数据」各占一行。
    // 音量与语速仍是两个独立开关（不强行绑在一起——有人只要音量不要语速），
    // 只是各自从 3 行压成 1 行。
    var showLoudnessBalanceDialog by remember { mutableStateOf(false) }
    var showResetLoudnessDialog by remember { mutableStateOf(false) }
    if (showResetLoudnessDialog) {
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            onDismissRequest = { showResetLoudnessDialog = false },
            title = { Text(stringResource(R.string.loudness_reset)) },
            text = { Text(stringResource(R.string.loudness_reset_confirm, learnedCount)) },
            confirmButton = {
                TextButton(onClick = {
                    SpeakerLoudnessManager.reset()
                    learnedCount = 0
                    showResetLoudnessDialog = false
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showResetLoudnessDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
    if (showLoudnessBalanceDialog) {
        // 目标值草稿：应用才落盘，取消保持原值；重置学习数据是即时动作（带二次确认）
        var loudnessTargetDraft by remember { mutableFloatStateOf(SystemTtsConfig.loudnessTargetDb.value) }
        val sliderDescStyle = MaterialTheme.typography.bodySmall.copy(
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        AppDialog(
            onDismissRequest = { showLoudnessBalanceDialog = false },
            title = { Text(stringResource(R.string.loudness_balance)) },
            content = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        value = loudnessTargetDraft,
                        onValueChange = { loudnessTargetDraft = it.fastRoundToInt().toFloat() },
                        valueRange = -24f..-10f,
                        steps = 13,
                        step = 1f,
                        buttonSteps = 1f,
                        buttonLongSteps = 2f,
                        text = "${stringResource(R.string.loudness_target)}：" +
                            "${loudnessTargetDraft.fastRoundToInt()} dB",
                    )
                    Text(
                        text = stringResource(R.string.loudness_target_summary),
                        style = sliderDescStyle,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.loudness_reset),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = stringResource(R.string.loudness_reset_summary, learnedCount),
                                style = sliderDescStyle,
                            )
                        }
                        TextButton(onClick = { showResetLoudnessDialog = true }) {
                            Text(stringResource(R.string.reset))
                        }
                    }
                }
            },
            buttons = {
                Row(Modifier.fillMaxWidth()) {
                    TextButton(onClick = { showLoudnessBalanceDialog = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        SystemTtsConfig.loudnessTargetDb.value =
                            loudnessTargetDraft.coerceIn(-24f, -10f)
                        showLoudnessBalanceDialog = false
                    }) {
                        Text(stringResource(R.string.audio_params_apply))
                    }
                }
            },
        )
    }
    SettingItem(search, "音量统一", "响度", "loudness", "统一", "目标", "重置", "清空", "学习", "音量") {
        BasePreferenceWidget(
            onClick = { showLoudnessBalanceDialog = true },
            icon = { Icon(Icons.Default.Audiotrack, null) },
            title = { Text(stringResource(R.string.loudness_balance)) },
            subTitle = {
                Text(
                    stringResource(
                        R.string.loudness_balance_summary,
                        "${SystemTtsConfig.loudnessTargetDb.value.fastRoundToInt()} dB",
                        learnedCount
                    )
                )
            },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = loudnessEnabled,
                    onCheckedChange = { loudnessEnabled = it },
                    colors = SwitchDefaults.colors(
                        uncheckedTrackColor = neutralSwitchUncheckedTrackColor()
                    ),
                )
                // 右侧 ›：12-21 用户定稿「› = 点开还有下一层，新页面或弹窗都算」，
                // 不再限定「只给进新页面」。同页「全局音频参数」等弹窗行同样带 ›，
                // 开关（就地开/关）+ ›（点开弹窗）在这行并存，各管一头。
                Icon(
                    imageVector = Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    // ===== 语速统一（12-06 新增，与响度同架构但**两级**）=====
    // 用户原话：「语速肯定要先像响度一样拉平，再起调整体」——
    // 旧的全局语速是让所有人乘同一个数，差异原样保留，所以永远调不齐；
    // 这里的语速对齐先给每个发音人**各自不同**的增益把差异消掉，
    // 再在 ⋮ 的「全局音频参数」里整体调快慢。两层相乘，互不干扰。
    var speedBalanceEnabled by remember { SystemTtsConfig.isSpeedBalanceEnabled }
    var showSpeedBalanceDialog by remember { mutableStateOf(false) }
    var showResetSpeedDialog by remember { mutableStateOf(false) }
    if (showResetSpeedDialog) {
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            onDismissRequest = { showResetSpeedDialog = false },
            title = { Text(stringResource(R.string.speed_reset)) },
            text = { Text(stringResource(R.string.speed_reset_confirm, speedLearnedCount)) },
            confirmButton = {
                TextButton(onClick = {
                    SpeakerSpeedManager.reset()
                    speedLearnedCount = 0
                    showResetSpeedDialog = false
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showResetSpeedDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
    if (showSpeedBalanceDialog) {
        var speedTargetDraft by remember { mutableFloatStateOf(SystemTtsConfig.speedTargetCharsPerSec.value) }
        val sliderDescStyle = MaterialTheme.typography.bodySmall.copy(
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        AppDialog(
            onDismissRequest = { showSpeedBalanceDialog = false },
            title = { Text(stringResource(R.string.speed_balance)) },
            content = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        value = speedTargetDraft,
                        onValueChange = { speedTargetDraft = (it * 20f).fastRoundToInt() / 20f },
                        valueRange = 3f..8f,
                        step = 0.05f,
                        buttonSteps = 0.05f,
                        buttonLongSteps = 0.1f,
                        text = "${stringResource(R.string.speed_target)}：" +
                            "${"%.2f".format(speedTargetDraft)} 字/秒",
                    )
                    Text(
                        text = stringResource(R.string.speed_target_summary),
                        style = sliderDescStyle,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.speed_reset),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = stringResource(R.string.speed_reset_summary, speedLearnedCount),
                                style = sliderDescStyle,
                            )
                        }
                        TextButton(onClick = { showResetSpeedDialog = true }) {
                            Text(stringResource(R.string.reset))
                        }
                    }
                }
            },
            buttons = {
                Row(Modifier.fillMaxWidth()) {
                    TextButton(onClick = { showSpeedBalanceDialog = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        SystemTtsConfig.speedTargetCharsPerSec.value =
                            speedTargetDraft.coerceIn(3f, 8f)
                        showSpeedBalanceDialog = false
                    }) {
                        Text(stringResource(R.string.audio_params_apply))
                    }
                }
            },
        )
    }
    SettingItem(search, "语速统一", "speed", "均衡", "统一", "语速", "目标", "重置", "清空", "学习") {
        BasePreferenceWidget(
            onClick = { showSpeedBalanceDialog = true },
            icon = { Icon(Icons.Default.Speed, null) },
            title = { Text(stringResource(R.string.speed_balance)) },
            subTitle = {
                Text(
                    stringResource(
                        R.string.speed_balance_summary,
                        "${"%.2f".format(SystemTtsConfig.speedTargetCharsPerSec.value)} 字/秒",
                        speedLearnedCount
                    )
                )
            },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = speedBalanceEnabled,
                    onCheckedChange = { speedBalanceEnabled = it },
                    colors = SwitchDefaults.colors(
                        uncheckedTrackColor = neutralSwitchUncheckedTrackColor()
                    ),
                )
                // 同「音量统一」：点整行打开弹窗，带 ›
                Icon(
                    imageVector = Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    var silenceAudio by remember { SystemTtsConfig.isSilenceSkipAudio }
    SettingItem(search, "静音", "silence", "空音频", "跳过") {
        SwitchPreference(
            title = { Text(stringResource(R.string.silent_audio)) },
            subTitle = { Text(stringResource(R.string.silent_audio_summary)) },
            checked = silenceAudio,
            onCheckedChange = {
                silenceAudio = it
            },
            icon = { Icon(Icons.Default.StackedLineChart, null) }
        )
    }

    var segmentPause by remember { SystemTtsConfig.segmentPauseMs }
    val segmentPauseLabel = "${segmentPause}ms"
    SettingItem(search, "分段停顿", "停顿", "pause", "segment") {
        // 与其他滑杆设置统一：点卡片弹 AppDialog 居中对话框，即调即存（用户 09-08 方案A 定稿）
        SliderPreference(
            title = { Text(stringResource(id = R.string.segment_pause)) },
            subTitle = { Text(stringResource(id = R.string.segment_pause_summary)) },
            value = segmentPause.toFloat(),
            // LabelSlider 内部 Slider 是连续的(steps仅用于无障碍)，50ms步进靠这里吸附实现
            onValueChange = { segmentPause = (it / 50f).fastRoundToInt() * 50 },
            valueRange = 0f..1000f,
            steps = 19,
            buttonSteps = 50f,
            buttonLongSteps = 100f,
            icon = { Icon(Icons.Default.AccessTime, null) },
            label = segmentPauseLabel,
        )
    }

    // ===== 12-26 句尾静音（语速拉平配套） =====
    // 按段尾标点分三档固定句尾静音（句末/逗号/无标点）。一个入口 + 弹窗放三个滑杆，
    // 与「检测尾音」同一套模式（开关无、直接点整行改参数）。
    // 标点分档口径见 lib-tts 的 TailSilenceTier；默认 600 / 320 / 260 ms。
    var showTailFixedDialog by remember { mutableStateOf(false) }
    SettingItem(search, "句尾静音", "tail", "句尾", "标点", "停顿", "气口", "silence", "fixed") {
        BasePreferenceWidget(
            onClick = { showTailFixedDialog = true },
            title = { Text(stringResource(id = R.string.tail_fixed)) },
            subTitle = { Text(stringResource(id = R.string.tail_fixed_summary)) },
            icon = { Icon(Icons.Default.Timer, null) },
        ) {
            Icon(
                imageVector = Icons.Default.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (showTailFixedDialog) {
        var draftSentence by remember { mutableIntStateOf(SystemTtsConfig.tailFixedSentenceMs.value) }
        var draftClause by remember { mutableIntStateOf(SystemTtsConfig.tailFixedClauseMs.value) }
        var draftNoPunct by remember { mutableIntStateOf(SystemTtsConfig.tailFixedNoPunctMs.value) }
        val sliderDescStyle = MaterialTheme.typography.bodySmall.copy(
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        AppDialog(
            onDismissRequest = { showTailFixedDialog = false },
            title = { Text(stringResource(id = R.string.tail_fixed)) },
            content = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = stringResource(id = R.string.tail_fixed_dialog_desc),
                        style = sliderDescStyle,
                    )

                    // 句末档（。！？…），0..1000ms，50ms 步进
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        value = draftSentence.toFloat(),
                        onValueChange = { draftSentence = (it / 50f).fastRoundToInt() * 50 },
                        valueRange = 0f..1000f,
                        steps = 19,
                        step = 50f,
                        buttonSteps = 50f,
                        buttonLongSteps = 100f,
                        text = "${stringResource(id = R.string.tail_fixed_sentence_short)}：${draftSentence} ms",
                    )
                    Text(
                        text = stringResource(id = R.string.tail_fixed_sentence_summary),
                        style = sliderDescStyle,
                    )

                    // 逗号类档（，、；：—）
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        value = draftClause.toFloat(),
                        onValueChange = { draftClause = (it / 50f).fastRoundToInt() * 50 },
                        valueRange = 0f..1000f,
                        steps = 19,
                        step = 50f,
                        buttonSteps = 50f,
                        buttonLongSteps = 100f,
                        text = "${stringResource(id = R.string.tail_fixed_clause_short)}：${draftClause} ms",
                    )
                    Text(
                        text = stringResource(id = R.string.tail_fixed_clause_summary),
                        style = sliderDescStyle,
                    )

                    // 无标点档
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        value = draftNoPunct.toFloat(),
                        onValueChange = { draftNoPunct = (it / 50f).fastRoundToInt() * 50 },
                        valueRange = 0f..1000f,
                        steps = 19,
                        step = 50f,
                        buttonSteps = 50f,
                        buttonLongSteps = 100f,
                        text = "${stringResource(id = R.string.tail_fixed_nopunct_short)}：${draftNoPunct} ms",
                    )
                    Text(
                        text = stringResource(id = R.string.tail_fixed_nopunct_summary),
                        style = sliderDescStyle,
                    )
                }
            },
            buttons = {
                Row(Modifier.fillMaxWidth()) {
                    TextButton(onClick = { showTailFixedDialog = false }) {
                        Text(stringResource(id = R.string.cancel))
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        draftSentence = 600
                        draftClause = 320
                        draftNoPunct = 260
                    }) {
                        Text(stringResource(id = R.string.reset))
                    }
                    TextButton(onClick = {
                        SystemTtsConfig.tailFixedSentenceMs.value = draftSentence.coerceIn(0, 1000)
                        SystemTtsConfig.tailFixedClauseMs.value = draftClause.coerceIn(0, 1000)
                        SystemTtsConfig.tailFixedNoPunctMs.value = draftNoPunct.coerceIn(0, 1000)
                        showTailFixedDialog = false
                    }) {
                        Text(stringResource(id = R.string.audio_params_apply))
                    }
                }
            },
        )
    }

    var prefetchConcurrency by remember { SystemTtsConfig.prefetchConcurrency }
    val prefetchLabel = "${prefetchConcurrency}路"
    // 11-30：设置项改名「播放并发数」（原名「预取并发数」易被误当成预热并发，
    // 实际控制的是播放请求内分段并发 + 引擎实例池，预热并发另有独立实现）。
    // 搜索词同时保留新旧两套关键词，别让记得旧名的用户搜不到。
    SettingItem(search, "预取", "并发", "concurrency", "prefetch", "播放", "池") {
        SliderPreference(
            title = { Text(stringResource(id = R.string.prefetch_concurrency)) },
            subTitle = { Text(stringResource(id = R.string.prefetch_concurrency_summary)) },
            value = prefetchConcurrency.toFloat(),
            // LabelSlider 内部 Slider 是连续的，整数步进靠这里吸附实现
            onValueChange = { prefetchConcurrency = it.fastRoundToInt() },
            valueRange = 1f..8f,
            steps = 6,
            buttonSteps = 1f,
            buttonLongSteps = 2f,
            icon = { Icon(Icons.Default.Speed, null) },
            label = prefetchLabel,
        )
    }

    var streamPlay by remember { SystemTtsConfig.isStreamPlayModeEnabled }
    SettingItem(search, "流式", "stream", "播放模式") {
        SwitchPreference(
            title = { Text(stringResource(id = R.string.stream_audio_mode)) },
            subTitle = { Text(stringResource(id = R.string.stream_audio_mode_summary)) },
            checked = streamPlay,
            onCheckedChange = { streamPlay = it },
            icon = { Icon(Icons.Default.Waves, null) }
        )
    }

    // 系统侧调用自检入口已删（2026-11-06 用户令「还是删了这个键吧，不想要了」）。
    // 测量核心保留在 lib-tts/selftest/（AudioHealthAnalyzer + SystemTtsSelfTest）：
    // 它是唯一的音频质量测量工具，将来排障（底噪/削波/断音）时可直接调用，
    // 不必重写。口径见 技术文档\TTS提速诊断口径与结论.md。

    // 交换试听/编辑按钮位置（10-05 用户令：从「常用」挪回本区，并排在「多语音」之前）
    var wrapButton by remember { AppConfig.isSwapListenAndEditButton }
    SettingItem(search, "交换", "按钮", "button", "试听", "编辑") {
        SwitchPreference(
            title = { Text(stringResource(id = R.string.pref_swap_listen_and_edit_button)) },
            subTitle = {},
            checked = wrapButton,
            onCheckedChange = { wrapButton = it },
            icon = {
                Icon(Icons.Default.Headset, contentDescription = null)
            }
        )
    }

    var targetMultiple by remember { SystemTtsConfig.isVoiceMultipleEnabled }
    SettingItem(search, "多语音", "voice", "并行", "多角色") {
        SwitchPreference(
            title = { Text(stringResource(id = R.string.voice_multiple_option)) },
            subTitle = { Text(stringResource(id = R.string.voice_multiple_summary)) },
            checked = targetMultiple,
            onCheckedChange = { targetMultiple = it },
            icon = {
                Icon(Icons.Default.SelectAll, contentDescription = null)
            }
        )
    }

    var groupMultiple by remember { SystemTtsConfig.isGroupMultipleEnabled }
    SettingItem(search, "多组", "groups", "并行", "多角色") {
        SwitchPreference(
            title = { Text(stringResource(id = R.string.groups_multiple)) },
            subTitle = { Text(stringResource(id = R.string.groups_multiple_summary)) },
            checked = groupMultiple,
            onCheckedChange = { groupMultiple = it },
            icon = {
                Icon(Icons.Default.Groups, contentDescription = null)
            }
        )
    }

    // 两个长度限制（10-05 用户令：自「其他」区迁回本区末尾——它们改的是列表页"标签/名称"的
    // 显示截断，属朗读与列表呈现，放「其他」不贴切）
    // 消费点：Item.kt 里对**显示**的标签/名字做截断（不改数据、不影响朗读匹配）
    var limitTagLen by remember { AppConfig.limitTagLength }
    val limitTagLenString =
        if (limitTagLen == 0) stringResource(id = R.string.unlimited) else limitTagLen.toString()
    SettingItem(search, "标签", "tag", "限制长度", "长度") {
        SliderPreference(
            title = { Text(stringResource(id = R.string.limit_tag_length)) },
            subTitle = { Text(stringResource(id = R.string.limit_tag_length_summary)) },
            value = limitTagLen.toFloat(),
            onValueChange = { limitTagLen = it.toInt() },
            valueRange = 0f..20f,
            // 整数吸附：拖动值按 1 吸附，与音频参数滑杆同款档位手感（10-06 用户反馈）
            step = 1f,
            icon = { Icon(Icons.Default.Tag, null) },
            label = limitTagLenString
        )
    }

    var limitNameLen by remember { AppConfig.limitNameLength }
    val limitNameLenString =
        if (limitNameLen == 0) stringResource(id = R.string.unlimited) else limitNameLen.toString()
    SettingItem(search, "名称", "name", "限制长度", "长度") {
        SliderPreference(
            title = { Text(stringResource(id = R.string.limit_name_length)) },
            subTitle = { Text(stringResource(id = R.string.limit_name_length_summary)) },
            value = limitNameLen.toFloat(),
            onValueChange = { limitNameLen = it.toInt() },
            // 上限 30（10-06 用户令：「阳光甜妹」这类格外长的名字 20 不够挑）；
            // 默认 **15**（10-06 当天二调：20 偏长、去省略号后 16 字宽度封顶。原注释写「默认仍 20」，
            // 是二调漏改的残留，12-06 核对 AppConfig.kt:79 实际值后订正）
            valueRange = 0f..30f,
            // 整数吸附：拖动值按 1 吸附（顺手；原 it.toInt() 向下取整导致值与滑块错半格）
            step = 1f,
            icon = { Icon(Icons.Default.TextFields, null) },
            label = limitNameLenString
        )
    }
    } // 朗读与播放区收尾（10-05 分区）
    } else {
    // 稳定性（子页形态，10-05 用户令：由"页面内折叠"改为独立子页；标题在子页顶栏，卡内不出标题）
    SettingsGroup(
        title = { Text("稳定性") },
        show = !search.active(),
        showHeader = false,
    ) {
    // ===== 12-21 尾音检测 =====
    // 12-21 用户令：设置列表里只放一个「检测尾音」入口（跟 U阅 的「检测尾音」弹窗一样，
    // 一个界面把总开关和 4 个参数全包了），不把 5 个控件摊在列表里。
    // 放在稳定性区第一项：它默认开启、直接决定每段听感是否「没念完就跳」，重要程度最高；
    // 重试次数/请求超时/看门狗等调参项放它后面。
    var tailCheckEnabled by remember { SystemTtsConfig.isTailCheckEnabled }
    var showTailCheckDialog by remember { mutableStateOf(false) }
    SettingItem(search, "尾音", "tail", "检测", "截断", "戛然而止", "打回", "重合成", "阈值", "门限", "豁免") {
        BasePreferenceWidget(
            // 点整行（文字/图标）打开参数弹窗；右侧开关直接开/关（12-21 用户令：
            // 开关放外面、右侧加展开箭头）
            onClick = { showTailCheckDialog = true },
            title = { Text(stringResource(id = R.string.tail_check)) },
            subTitle = { Text(stringResource(id = R.string.tail_check_summary)) },
            icon = { Icon(Icons.Default.StackedLineChart, null) },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = tailCheckEnabled,
                    onCheckedChange = { tailCheckEnabled = it },
                    colors = SwitchDefaults.colors(
                        uncheckedTrackColor = neutralSwitchUncheckedTrackColor()
                    ),
                )
                // 同上：点整行打开参数弹窗，带 ›
                Icon(
                    imageVector = Icons.Default.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (showTailCheckDialog) {
        // 开关已在列表行上（点一下就地开/关），这里**不再重复放开关**：弹窗只管 4 个
        // 进阶参数，避免同一状态两个入口、两套草稿打架。布局与「全局音频参数」弹窗同一套
        // （AppDialog + LabelSlider：左列名称/当前值，右侧 − 滑杆 ＋，取消 / 重置 / 应用）。
        var tailRetry by remember { mutableIntStateOf(SystemTtsConfig.tailCheckMaxRetry.value) }
        var tailHardCut by remember { mutableFloatStateOf(SystemTtsConfig.tailCheckHardCutDb.value) }
        var tailAudible by remember { mutableFloatStateOf(SystemTtsConfig.tailCheckAudibleDb.value) }
        var tailMinDuration by remember { mutableIntStateOf(SystemTtsConfig.tailCheckMinDurationMs.value) }
        val sliderDescStyle = MaterialTheme.typography.bodySmall.copy(
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        AppDialog(
            onDismissRequest = { showTailCheckDialog = false },
            title = { Text(stringResource(id = R.string.tail_check)) },
            content = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = stringResource(id = R.string.tail_check_dialog_desc),
                        style = sliderDescStyle,
                    )

                    // 打回次数
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        value = tailRetry.toFloat(),
                        onValueChange = { tailRetry = it.fastRoundToInt() },
                        valueRange = 0f..5f,
                        steps = 4,
                        step = 1f,
                        buttonSteps = 1f,
                        buttonLongSteps = 2f,
                        text = "${stringResource(id = R.string.tail_check_retry)}：$tailRetry",
                    )
                    Text(
                        text = stringResource(id = R.string.tail_check_retry_summary),
                        style = sliderDescStyle,
                    )

                    // 硬切判定阈值（dB）
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        value = tailHardCut,
                        onValueChange = { tailHardCut = it.fastRoundToInt().toFloat() },
                        valueRange = 5f..40f,
                        steps = 34,
                        step = 1f,
                        buttonSteps = 1f,
                        buttonLongSteps = 5f,
                        text = "${stringResource(id = R.string.tail_check_hard_cut_short)}：" +
                            "${tailHardCut.fastRoundToInt()} dB",
                    )
                    Text(
                        text = stringResource(id = R.string.tail_check_hard_cut_db_summary),
                        style = sliderDescStyle,
                    )

                    // 可听门限（dB）
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        value = tailAudible,
                        onValueChange = { tailAudible = it.fastRoundToInt().toFloat() },
                        valueRange = 3f..30f,
                        steps = 26,
                        step = 1f,
                        buttonSteps = 1f,
                        buttonLongSteps = 5f,
                        text = "${stringResource(id = R.string.tail_check_audible_short)}：" +
                            "${tailAudible.fastRoundToInt()} dB",
                    )
                    Text(
                        text = stringResource(id = R.string.tail_check_audible_db_summary),
                        style = sliderDescStyle,
                    )

                    // 豁免时长（毫秒）
                    LabelSlider(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        value = tailMinDuration.toFloat(),
                        onValueChange = { tailMinDuration = (it / 100f).fastRoundToInt() * 100 },
                        valueRange = 100f..2000f,
                        steps = 18,
                        step = 100f,
                        buttonSteps = 100f,
                        buttonLongSteps = 500f,
                        text = "${stringResource(id = R.string.tail_check_min_duration_short)}：" +
                            "${tailMinDuration} ms",
                    )
                    Text(
                        text = stringResource(id = R.string.tail_check_min_duration_ms_summary),
                        style = sliderDescStyle,
                    )
                }
            },
            buttons = {
                // 按钮排布与「全局音频参数」弹窗统一：取消（左）｜ 重置 · 应用（右）
                Row(Modifier.fillMaxWidth()) {
                    TextButton(onClick = { showTailCheckDialog = false }) {
                        Text(stringResource(id = R.string.cancel))
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        // 回到默认阈值（2 次 / 8 dB / 5 dB / 200 ms），只改草稿，点应用才落盘
                        tailRetry = 2
                        tailHardCut = 8f
                        tailAudible = 5f
                        tailMinDuration = 200
                    }) {
                        Text(stringResource(id = R.string.reset))
                    }
                    TextButton(onClick = {
                        SystemTtsConfig.tailCheckMaxRetry.value = tailRetry.coerceIn(0, 5)
                        SystemTtsConfig.tailCheckHardCutDb.value = tailHardCut.coerceIn(5f, 40f)
                        SystemTtsConfig.tailCheckAudibleDb.value = tailAudible.coerceIn(3f, 30f)
                        SystemTtsConfig.tailCheckMinDurationMs.value = tailMinDuration.coerceIn(100, 2000)
                        showTailCheckDialog = false
                    }) {
                        Text(stringResource(id = R.string.audio_params_apply))
                    }
                }
            },
        )
    }

    var maxRetry by remember { SystemTtsConfig.maxRetryCount }
    val maxRetryValue =
        if (maxRetry == 0) stringResource(id = R.string.no_retries) else maxRetry.toString()
    SettingItem(search, "最大重试", "重试", "retry", "次数") {
        SliderPreference(
            title = { Text(stringResource(id = R.string.max_retry_count)) },
            subTitle = { Text(stringResource(id = R.string.max_retry_count_summary)) },
            value = maxRetry.toFloat(),
            onValueChange = { maxRetry = it.fastRoundToInt() },
            valueRange = 0f..10f,
            steps = 9,
            icon = { Icon(Icons.Default.Repeat, null) },
            label = maxRetryValue,
        )
    }

    var retryAppendText by remember { SystemTtsConfig.retryAppendText }
    var showRetryAppendDialog by remember { mutableStateOf(false) }
    if (showRetryAppendDialog) {
        var text by remember { mutableStateOf(retryAppendText) }
        TextFieldDialog(
            title = stringResource(id = R.string.retry_append_text),
            text = text,
            onTextChange = { text = it },
            onDismissRequest = { showRetryAppendDialog = false },
            onConfirm = {
                retryAppendText = text
                showRetryAppendDialog = false
            }
        )
    }
    SettingItem(search, "重试附加", "retry append", "附加文本") {
        // 右侧不再重复第二个值（10-05 用户令）：本来副标题已写「未开启 / 已开启：xxx」，
        // 行尾又摆同一个值，同一信息两遍。12-21 起弹窗行也带 ›（点开还有下一层），
        // 由 BasePreferenceWidget 默认补，不再显式关掉。
        BasePreferenceWidget(
            onClick = { showRetryAppendDialog = true },
            icon = { Icon(Icons.Default.EditNote, null) },
            title = { Text(stringResource(id = R.string.retry_append_text)) },
            subTitle = {
                Text(
                    if (retryAppendText.isEmpty())
                        stringResource(id = R.string.retry_append_text_off)
                    else
                        stringResource(id = R.string.retry_append_text_on, retryAppendText)
                )
            },
        )
    }

    var restartOnMaxRetryMode by remember { SystemTtsConfig.restartOnMaxRetryMode }
    var restartMenuExpanded by remember { mutableStateOf(false) }
    SettingItem(search, "重启", "restart", "最大重试后", "崩溃") {
        DropdownPreference(
            expanded = restartMenuExpanded,
            onExpandedChange = { restartMenuExpanded = it },
            icon = { Icon(Icons.Default.RestartAlt, null) },
            title = { Text(stringResource(id = R.string.restart_on_max_retry)) },
            subTitle = {
                Text(
                    when (restartOnMaxRetryMode) {
                        1 -> stringResource(id = R.string.restart_on_max_retry_direct)
                        2 -> stringResource(id = R.string.restart_on_max_retry_after_empty)
                        else -> stringResource(id = R.string.restart_on_max_retry_off)
                    }
                )
            },
            actions = {
                DropdownMenuItem(
                    text = { Text(stringResource(id = R.string.restart_on_max_retry_off)) },
                    onClick = {
                        restartMenuExpanded = false
                        restartOnMaxRetryMode = 0
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(id = R.string.restart_on_max_retry_direct)) },
                    onClick = {
                        restartMenuExpanded = false
                        restartOnMaxRetryMode = 1
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(id = R.string.restart_on_max_retry_after_empty)) },
                    onClick = {
                        restartMenuExpanded = false
                        restartOnMaxRetryMode = 2
                    }
                )
            }
        )
    }

    var standbyTriggeredIndex by remember { SystemTtsConfig.standbyTriggeredRetryIndex }
    val standbyTriggeredIndexValue = standbyTriggeredIndex.toString()
    SettingItem(search, "待机", "standby", "重试序号", "序号") {
        SliderPreference(
            title = { Text(stringResource(id = R.string.systts_standby_triggered_retry_index)) },
            subTitle = { Text(stringResource(id = R.string.systts_standby_triggered_retry_index_summary)) },
            value = standbyTriggeredIndex.toFloat(),
            onValueChange = { standbyTriggeredIndex = it.fastRoundToInt() },
            valueRange = 0f..10f,
            steps = 9,
            icon = { Icon(Icons.Default.NightsStay, null) },
            label = standbyTriggeredIndexValue
        )
    }


    var requestTimeout by remember { SystemTtsConfig.requestTimeout }
    // ===== 12-09 复核修（滑块与真实生效值打对台）=====
    // 原滑块 1..300 秒，但实际生效值是
    //   max(本值, 3s + 250ms/字) 且**封顶 50 秒**（AbstractMixSynthesizer.ATTEMPT_BUDGET_CEIL_MS，
    //   12-09 由 30s 抬到 40s）。老配置里存着 60s/120s 的，滑块显示 60、行为 40，
    //   用户会以为「调大了没生效」。
    // 修法：滑块上限收到与代码同一个常量，读出来的旧值也按同一个上限收敛显示，
    //   并且副标题里直接写明「长句会自动放宽、单次封顶 50 秒、同段合计封顶 60 秒」。
    val timeoutCeilSec = (AbstractMixSynthesizer.ATTEMPT_BUDGET_CEIL_MS / 1000).toInt()
    if (requestTimeout / 1000 > timeoutCeilSec) {
        // 旧配置超上限：落一次收敛，避免「显示 60s、实际 40s」长期漂移
        LaunchedEffect(requestTimeout) { requestTimeout = timeoutCeilSec * 1000 }
    }
    val requestTimeoutValue = "${requestTimeout / 1000}s"
    SettingItem(search, "请求超时", "超时", "timeout", "request") {
        SliderPreference(
            title = { Text(stringResource(id = R.string.request_timeout)) },
            subTitle = { Text(stringResource(id = R.string.request_timeout_summary)) },
            value = (requestTimeout / 1000).toFloat(),
            onValueChange = { requestTimeout = it.toInt() * 1000 },
            valueRange = 1f..timeoutCeilSec.toFloat(),
            icon = { Icon(Icons.Default.AccessTime, null) },
            label = requestTimeoutValue
        )
    }

    var watchdogSeconds by remember { SystemTtsConfig.timeoutWatchdogSeconds }
    val watchdogValue = if (watchdogSeconds == 0) stringResource(id = R.string.disabled) else "${watchdogSeconds}s"
    SettingItem(search, "看门狗", "watchdog", "超时保护", "超时") {
        SliderPreference(
            title = { Text(stringResource(id = R.string.timeout_watchdog)) },
            subTitle = { Text(stringResource(id = R.string.timeout_watchdog_summary)) },
            value = watchdogSeconds.toFloat(),
            onValueChange = { watchdogSeconds = it.toInt() },
            valueRange = 0f..120f,
            icon = { Icon(Icons.Default.Timer, null) },
            label = watchdogValue
        )
    }

    } // 稳定性区收尾
    }
}
