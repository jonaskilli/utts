package com.github.jing332.tts_server_android.compose.systts

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NavigateBefore
import androidx.compose.material.icons.automirrored.filled.NavigateNext
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drake.net.utils.withMain
import com.github.jing332.common.audio.AudioPlayer
import com.github.jing332.common.utils.messageChain
import com.github.jing332.common.utils.toParamText
import com.github.jing332.common.utils.sizeToReadable
import com.github.jing332.compose.widgets.AppDialog
import com.github.jing332.compose.widgets.LoadingContent
import com.github.jing332.database.entities.systts.AudioParams
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.TextToSpeechSource
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.CachedEngineManager
import com.github.jing332.tts.localPlaybackParamsFor
import com.github.jing332.tts.SpeakerRateComposer
import com.github.jing332.tts.speed.SpeakerOutputVolumeManager
import com.github.jing332.tts.speed.SpeakerSpeedManager
import com.github.jing332.tts.speed.SpeedText
import com.github.jing332.tts.resolveTtsPlayback
import com.github.jing332.tts.loudness.SpeakerLoudnessManager
import com.github.jing332.tts.speech.EngineState
import com.github.jing332.tts.speech.TextToSpeechProvider
import com.github.jing332.tts.speech.plugin.engine.bridgeStreamFormat
import com.github.jing332.tts.synthesizer.SystemParams
import com.github.jing332.tts.synthesizer.TtsConfiguration
import com.github.jing332.tts.synthesizer.TtsConfiguration.Companion.toVO
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.conf.AppConfig
import com.github.jing332.tts_server_android.conf.SysTtsConfig
import com.github.jing332.tts_server_android.service.systts.help.EmptyAudioConfigCleaner
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.IOException
import splitties.init.appCtx


private val logger = KotlinLogging.logger("AuditionDialog")

@OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    // ModalBottomSheet / rememberModalBottomSheetState 是实验 API（10-12 换底部弹层引入）
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)
@Composable
fun AuditionDialog(
    systts: SystemTtsV2,
    text: String = AppConfig.testSampleText.value,

    // 草稿覆盖（用户 09-17：音频参数滑杆调完即听，不必先应用）：配置层由调用方把草稿拼进
    // [systts]（withAudioParams），插件/全局两层由这两个 override 带入（null=读库值）。
    // 须位于 [config] 之前——config 的默认值表达式要引用它们，保证「终值行显示」与
    // 「给引擎的合成参数」两处读到同一套草稿。
    pluginParamsOverride: AudioParams? = null,
    globalParamsOverride: AudioParams? = null,

    // 与实际朗读同源：三层叠加(插件×配置×全局)并共享插件/本机参数路由，
    // 试听听到的即为真实播放效果，分组/子分组仅组织列表、不参与倍率。
    // 12-06 重构：三层手调作废后全局参数已无消费方（resolveTtsPlayback 恒返回默认值），
    // 不再读 SysTtsConfig 的旧全局三项，避免让人误以为它们还生效。
    config: TtsConfiguration = resolveTtsPlayback(
        systts,
        pluginParamsOverride = pluginParamsOverride,
    )?.configuration ?: (systts.config as TtsConfigurationDTO).toVO(),
    engine: TextToSpeechProvider<TextToSpeechSource>? = null,
    voiceId: Any? = null,
    autoDismiss: Boolean = true,
    hasPrev: Boolean = false,
    hasNext: Boolean = false,
    onCategoryAssigned: ((voiceId: Any, categoryName: String?) -> Unit)? = null,
    onPrev: (() -> Unit)? = null,
    onNext: (() -> Unit)? = null,
    // 当前声音已分配的分类（回看时显示，重选分类即覆盖改派）
    assignedCategory: String? = null,
    // 进度序号，如 "12/50"
    progressText: String? = null,
    // 完成（10-10 用户令：批量分类态没有"保存键"，分完只能干关）：非 null 时底部动作行
    // 右侧挂「完成」文字键——点了关弹窗回到列表（分类已实时写入列表数据，无需另存）
    onFinish: (() -> Unit)? = null,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    var error by remember { mutableStateOf("") }
    var info by remember { mutableStateOf("") }
    val audioPlayer = remember { AudioPlayer(context) }

    DisposableEffect(systts) {
        onDispose {
            audioPlayer.stop()
        }
    }

    // 弹窗出现即后台预热引擎，缩短首次播放出声延迟（静默，不输出日志）
    LaunchedEffect(systts) {
        launch(Dispatchers.IO) {
            runCatching {
                val e = engine ?: CachedEngineManager.getEngineForPreview(appCtx, config.source) ?: return@runCatching
                // !Initialized(含预热中 Initializing):挂起等待完成,保证预热协程结束时引擎必然就绪
                if (e.state != EngineState.Initialized) e.onInit()
            }
        }
    }

    // 试听执行代次（10-10 用户令「失败加重播键」）：每次 +1 重跑 LaunchedEffect 合成段；
    // 重播=清错误再触发新一代
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(systts, attempt) {
        error = ""
        info = ""
        launch(Dispatchers.IO) {
            // 12-21：试听也纳入空音频配置自动清理（只删已保存且音色仍匹配的配置项；
            // 广场/未保存草稿的临时 systts 在库里核对不上，不会误删）。
            val auditionSource = (systts.config as? TtsConfigurationDTO)?.source as? PluginTtsSource
            // 每次进入 LaunchedEffect（含重开弹窗）都要是新的一代，不能只用 attempt：
            // attempt 每次开弹窗都从 0 起，重开后会与上次同 id 而被去重。
            val auditionAttemptId = "audition-${systts.id}-${System.nanoTime()}"
            fun autoDeleteMessage(e: Throwable): String? {
                val deleted = runCatching {
                    EmptyAudioConfigCleaner.onFailure(
                        configId = systts.id,
                        source = auditionSource,
                        cause = e,
                        attemptId = auditionAttemptId,
                    )
                }.getOrNull() ?: return null
                return if (deleted.reassignedRoles > 0)
                    context.getString(
                        R.string.empty_audio_config_deleted_reassigned,
                        deleted.displayName,
                        deleted.reassignedRoles
                    )
                else
                    context.getString(R.string.empty_audio_config_deleted, deleted.displayName)
            }
            try {
                val e = engine ?: CachedEngineManager.getEngineForPreview(appCtx, config.source)
                ?: throw IllegalStateException("engine is null")

                // 必须用 !Initialized 判定:预热协程可能正把 state 置为 Initializing,
                // 旧写法 is Uninitialized 会跳过等待直接 getStream,撞上 mEngine 未就绪
                // 抛 "Engine not initialized"(首次导入即试听必现,第二次才成功)
                if (e.state != EngineState.Initialized) e.onInit()
                val resolvedProviderParams = resolveTtsPlayback(
                    systts,
                    pluginParamsOverride = pluginParamsOverride,
                )?.providerParams(text, SysTtsConfig.requestTimeout.toLong()) ?: SystemParams(
                    text = text,
                    speed = config.audioParams.speed,
                    volume = config.audioParams.volume,
                    pitch = config.audioParams.pitch,
                    requestTimeout = SysTtsConfig.requestTimeout.toLong()
                )
                if (e.isSyncPlay(config.source)) {
                    e.syncPlay(
                        resolvedProviderParams,
                        config.source
                    )
                } else {
                    val stream = e.getStream(
                        resolvedProviderParams,
                        config.source
                    )
                    // 插件桥接流可能在 streamStart 声明裸 PCM(与 isNeedDecode 配置矛盾),
                    // 格式声明读流前后都可取,但必须在 readBytes 之外单独引用
                    val bridgePcmFormat = stream.bridgeStreamFormat()
                    val audio = stream.readBytes()
                    if (audio.isNotEmpty()) {
                        runCatching {
                            EmptyAudioConfigCleaner.onAudioSuccess(systts.id, auditionSource)
                        }
                    }
                    val declaredPcm =
                        bridgePcmFormat?.encoding?.startsWith("pcm", ignoreCase = true) == true
                    // 裸 PCM 无容器头,getSampleRateAndMime 探测结果为空,直接用 streamStart 声明值展示
                    val rateAndMime = if (declaredPcm)
                        Pair(bridgePcmFormat!!.sampleRate, "pcm")
                    else
                        com.github.jing332.common.audio.AudioDecoder.getSampleRateAndMime(audio)
                    withMain {
                        // 与日志/音频参数弹窗一致的最终倍率展示(仅≠1的项)：试听时明确知道当前生效的叠加参数
                        // 用户 09-10 定稿：去掉值后缀 x；项间改全角逗号（与日志发音人信息同款，
                        // 原空格分隔在多项连排时易看成一项）；值按实际精度（1.00→1.0、0.97→0.97）
                        // 用户 09-15 晚：本弹窗内跟「音频大小: 」等同款格式——标签后半角冒号+空格
                        //（仅此弹窗，日志行/音频参数弹窗的「语速1.45」连排口径不动）
                        val p = config.audioParams
                        val paramsInfo = buildList {
                            if (kotlin.math.abs(p.speed - 1f) > 0.005f) add("语速: ${p.speed.toParamText()}")
                            if (kotlin.math.abs(p.volume - 1f) > 0.005f) add("音量: ${p.volume.toParamText()}")
                            if (kotlin.math.abs(p.pitch - 1f) > 0.005f) add("音高: ${p.pitch.toParamText()}")
                        }.joinToString("，")
                        info = context.getString(
                            R.string.systts_test_success_info, audio.size.toLong().sizeToReadable(),
                            rateAndMime.first, rateAndMime.second
                        ) + if (paramsInfo.isNotEmpty()) "\n$paramsInfo" else ""
                    }

                    // 与 DefaultResultProcessor 的三层补偿严格同源（12-06 用户令「同源吧」）。
                    //
                    // 这里曾经只施加响度增益，漏了两项，导致「试听听到的」和「实际朗读听到的」
                    // 不一致——用户拿试听判断统一语速效果时会被误导：
                    //   · 语速统一（SpeakerSpeedManager）：缺它 ⇒ 试听放的是发音人**原始语速**，
                    //     而朗读放的是拉平后的速度（千嶂这类差 3 倍以上，差别非常明显）；
                    //   · 总音量（SpeakerOutputVolumeManager）：缺它 ⇒「全局音频参数」里的
                    //     整体音量在试听里听不到，调了像没生效。
                    //
                    // ⚠️ 12-06 二次修（关键）：原先把「响度增益 × 总音量」塞进 ExoPlayer 的
                    // volume 参数——可该参数**取值范围被硬约束在 0.0~1.0，只能衰减不能放大**。
                    // 于是真朗读里 +3 倍、+2 倍的放大，试听里全被夹回 1.0 听不到，用户自然会觉得
                    // 「调三倍不够」。现在改为：把这两个增益交给 PCM 域处理器
                    // （setPcmGain → LoudnessAudioProcessor/OutputVolumeAudioProcessor，与朗读链
                    // 同一套类），音量放大做在采样本身上，从而与真朗读真正同源。
                    // ExoPlayer 的 volume 仍传 localParams.volume（≤1 的局部值，现恒为 1.0）。
                    val loudnessGain = SpeakerLoudnessManager.infoFor(config).gain
                    // 12-10：全局层草稿覆盖——拖「全局」滑杆后直接点 ▶ 就要听到草稿值，
                    // 不必先点应用（用户令）。语速/音量/音高分别走三个 provider 的 override。
                    val g = globalParamsOverride
                    val speedInfo = SpeakerSpeedManager.speedFor(config, g?.speed)
                    // 12-09：三层手调乘在拉平之后，且与朗读同一份装配公式（SpeakerRateComposer）——
                    // 试听一向要求与朗读严格同源，三层恢复后这里必须跟着走，否则「试听正常、朗读不是」。
                    val outVolume = SpeakerRateComposer.volume(
                        config, SpeakerOutputVolumeManager.currentVolume(g?.volume)
                    )
                    audioPlayer.setPcmGain(loudnessGain, outVolume)
                    val localSpeed = SpeakerRateComposer.speed(config, speedInfo.speed)
                    val localPitch = SpeakerRateComposer.pitch(config, g?.pitch)
                    // 音量已全部由 setPcmGain 施加；ExoPlayer 的 volume 只保留 1.0（该参数只能衰减）
                    val localVolume = 1f

                    // 12-22 试听标定：试听放的就是正式朗读要用的那段音频，
                    // 播完顺手量一次语速，等于在配角色时提前把发音人标定好。
                    // 采样器挂在 Exo 处理链最前端（Sonic 变速之前），量到的是**原始语速**，
                    // 与 DefaultResultProcessor 口径一致；裸 PCM 直通 AudioTrack 的那条
                    // 不经过处理链，量到 0，下面 sec>0 的判断会跳过。
                    audioPlayer.resetSpeedSampling()
                    if (config.shouldDecode() && !declaredPcm)
                        audioPlayer.play(audio, localSpeed, localVolume, localPitch)
                    else
                        // 裸 PCM(声明或配置):AudioPlayer 会按采样率包 WAV 头/直通 AudioTrack
                        audioPlayer.play(
                            audio,
                            if (declaredPcm) bridgePcmFormat!!.sampleRate else config.audioFormat.sampleRate,
                            localSpeed, localVolume, localPitch
                        )
                    // 播完（play 是挂起函数，返回即播完）读这次的首尾跨度时长（含句中停顿）入库。
                    // reqId 留空：每次试听都是不同音频，重复计是应该的。
                    val seenSeconds = audioPlayer.sampledSpanSeconds()
                    if (seenSeconds > 0f) {
                        val chars = SpeedText.countEffectiveChars(text)
                        if (chars > 0) {
                            SpeakerSpeedManager.recordMeasured(config, chars, seenSeconds)
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    if (autoDismiss) onDismissRequest()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 弹窗关闭/切换时协程被取消，属正常行为，忽略
            } catch (e: IOException) {
                error = autoDeleteMessage(e) ?: e.cause.toString()
            } catch (e: Exception) {
                error = autoDeleteMessage(e) ?: e.messageChain
                logger.warn { e.stackTraceToString() }
            }
        }
    }
    // —— 弹窗形态按用途分岔（10-13 用户令「这种又不是分类，所以不需要那么大的底部弹窗。
    // 得做个区分」）：
    //  · 单条试听（非分类流，如声音下拉行内 🎧）：就一段音频信息+关闭，用**紧凑居中 AppDialog**
    //   ——大底部弹层纯属浪费空间；
    //  · 分类/批量试听流（分类标签三列+上一个/下一个+完成）：内容多、操作键要常驻，
    //    维持 10-12 的底部弹层（内容长、锚底不飘）。
    // 两态共享上面的引擎/播放/合成逻辑，只分壳。
    val categoryMode = onCategoryAssigned != null || onPrev != null || onNext != null
    if (!categoryMode) {
        AppDialog(
            onDismissRequest = onDismissRequest,
            title = { Text(stringResource(id = R.string.audition)) },
            content = {
                // AppDialog 的 content 槽是 BoxScope——多个子元素会**叠在同一位置**渲染
                //（10-13 实机实锤：声音名与「音频大小…」两段叠字）。包一层 Column 竖排。
                Column {
                if (systts.displayName.isNotBlank()) {
                    Text(
                        systts.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(bottom = 6.dp)
                    )
                }
                if (error.isNotEmpty()) {
                    SelectionContainer {
                        Text(
                            error,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    // 重播（10-10 用户令）：试听失败不必关弹窗重来，就地重发一次合成
                    TextButton(
                        onClick = { attempt++ },
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        Text("↻ 重播")
                    }
                }
                if (error.isEmpty())
                    LoadingContent(
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .fillMaxWidth(),
                        isLoading = info.isEmpty()
                    ) {
                        SelectionContainer {
                            Text(info, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            buttons = {
                TextButton(onClick = onDismissRequest) {
                    Text(stringResource(id = R.string.close))
                }
            }
        )
        return
    }
    // 分类/批量试听流：底部弹层（10-12 用户令「这个试听弹窗固定不住，你得不要让它下移」）：
    // 原来走 AppDialog（=自绘 Compose Dialog 窗口），两类毛病都来自那个内核：
    //   ① 本机（iQOO/OriginOS）系统排版会把 Dialog 窗口下移约一个导航栏高，贴底内容被裁；
    //   ② Dialog 按内容居中，合成中/出错时正文长度变化会让整块往下长，看着就是「飘」。
    // M3 的 ModalBottomSheet 走自己的弹层窗口机制、锚定底部，两个毛病一起消掉；
    // 三个槽（标题/正文/按钮）原样搬进 Column，行为不变
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        // 面板底统一（与换声弹窗/广场面板同色）
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        dragHandle = null,
        contentWindowInsets = { androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0) },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 4.dp)
        ) {
        // 退出键形态（目目 09-18 拍板方案①）：批量分类态=标题行「关闭」文字键——
        // 图标 ✕ 实机太不显眼（24/28dp 都试过），文字键直白且顶部锚定零溢出风险
        // （三枚键同排塞底部历史失败：内容宽 ~264dp 塞不下，末尾被挤成竖排）；
        // 单条试听态底部本就有「关闭」，标题行不再重复放退出键
            // ---- 标题行（原 AppDialog.title 槽，原样搬入）----
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(id = R.string.audition),
                    modifier = Modifier.weight(1f)
                )
                if (onPrev != null || onNext != null) {
                    TextButton(onClick = onDismissRequest) {
                        Text(stringResource(id = R.string.close))
                    }
                }
            }
            // ---- 正文（原 AppDialog.content 槽）----
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // 当前试听的声音名：分类时明确知道在给哪个发音人分配
                if (systts.displayName.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = if (assignedCategory.isNullOrBlank()) 6.dp else 2.dp)
                    ) {
                        Text(
                            systts.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                        // 进度序号：批量试听分类时知道进行到第几个
                        if (!progressText.isNullOrBlank()) {
                            Text(
                                progressText,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    // 已分配的分类回显：回看上一个声音时知道是否已设置过
                    if (!assignedCategory.isNullOrBlank()) {
                        Text(
                            buildString {
                                append("分类：$assignedCategory")
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                }

                // 仅失败时显示错误；正常试听不显示测试文本（文本本身仍用于合成）
                if (error.isNotEmpty()) {
                    SelectionContainer {
                        Text(
                            error,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    // 重播（10-10 用户令）：试听失败不必关弹窗重来，就地重发一次合成
                    TextButton(
                        onClick = { attempt++ },
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        Text("↻ 重播")
                    }
                }

                if (error.isEmpty())
                    LoadingContent(
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .fillMaxWidth(),
                        isLoading = info.isEmpty()
                    ) {
                        SelectionContainer {
                            Text(info, style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                // —— 分配分类：女性列 / 男性列 / 主角特殊旁白列 三列竖向排开，点击已选中的标签即取消（传 null） ——
                if (onCategoryAssigned != null && voiceId != null && error.isEmpty()) {
                    Text(
                        stringResource(id = R.string.assign_category_hint),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    // 三列布局：女性组、男性组、主角特殊旁白组，每列内部竖向堆叠标签，互不混排
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        com.github.jing332.compose.widgets.VoiceCategories.COLUMNS.forEach { column ->
                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.weight(1f)
                            ) {
                                column.forEach { category ->
                                    FilterChip(
                                        selected = category == assignedCategory,
                                        // 再次点击已选中的分类 = 取消分配（传 null）
                                        onClick = {
                                            onCategoryAssigned.invoke(
                                                voiceId,
                                                if (category == assignedCategory) null else category
                                            )
                                        },
                                        // 特例许可（用户 09-11 终裁"一并回原版"，推翻当日"不用改"）：回原版手调 12sp 标签
                                        label = { Text(category, fontSize = 12.sp) }
                                    )
                                }
                            }
                        }
                    }
                }

            }
            // ---- 按钮（原 AppDialog.buttons 槽）：Box 提供 BoxScope 接收者，签名不变 ----
            Box(Modifier.fillMaxWidth()) {
            if (onPrev != null || onNext != null) {
                // 分类/批量试听：切换按钮一行居中；批量分类态（onFinish 非空）的「完成」另起一行靠右。
                // 10-11 用户实机：「完成」原与「下一个」同层抢位（align Center 与 CenterEnd 叠在
                // 同一个 Box 里），窄屏两键贴死——拆成上下两行，各占一行互不挤压。
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (onPrev != null) {
                            TextButton(onClick = onPrev, enabled = hasPrev) {
                                Icon(Icons.AutoMirrored.Filled.NavigateBefore, contentDescription = "上一个")
                                Text("上一个")
                            }
                        }
                        if (onNext != null) {
                            TextButton(onClick = onNext, enabled = hasNext) {
                                Text("下一个")
                                Icon(Icons.AutoMirrored.Filled.NavigateNext, contentDescription = "下一个")
                            }
                        }
                    }
                    if (onFinish != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(onClick = onFinish) { Text("完成") }
                        }
                    }
                }
            } else {
                // 单条配置项试听：删除重播后底部不再空白，提供关闭按钮
                TextButton(onClick = onDismissRequest) {
                    Text(stringResource(id = R.string.close))
                }
            }
        }
        }
    }
}
