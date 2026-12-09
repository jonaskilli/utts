package com.github.jing332.tts

import com.github.jing332.database.dbm
import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.database.entities.systts.AudioParams
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.speech.plugin.PluginParameterRoute
import com.github.jing332.tts.speech.plugin.parameterRoute
import com.github.jing332.tts.synthesizer.TtsConfiguration
import com.github.jing332.tts.synthesizer.TtsConfiguration.Companion.toVO

/**
 * Final audio behavior for one persisted TTS configuration.
 *
 * Audio parameters deliberately have only three scopes: plugin × configuration × global.
 * Group and subgroup records are organizational metadata and never participate in playback.
 */
data class ResolvedTtsPlayback(
    val entity: SystemTtsV2,
    val configuration: TtsConfiguration,
    val plugin: Plugin?,
    val pluginRoute: PluginParameterRoute,
) {
    /**
     * Parameters sent to the provider. Plugin providers receive only dimensions they own;
     * local TTS engines own all dimensions and therefore receive the final result directly.
     */
    fun providerParams(text: String, requestTimeout: Long = 0L) =
        com.github.jing332.tts.synthesizer.SystemParams(
            text = text,
            // 12-06 重构：provider 拿到的参数不再来自三层手调。
            // 语速交给引擎侧的是 1.0——真正的变速由本机 Sonic 在管线里施加
            //（语速均衡要按发音人逐个拉平，必须在拿到音频、量出实际语速之后才能定，
            // 不能在请求阶段就交给引擎，否则引擎侧变速会让测量失真）。
            speed = 1f,
            volume = 1f,
            pitch = 1f,
            requestTimeout = requestTimeout,
        )

    /** Parameters for app-side processing after a provider has supplied audio. */
    val localPlaybackParams: AudioParams
        get() = localPlaybackParamsFor(configuration)
}

// 12-06 重构：原 multiplyParam（插件×配置项×全局 三层相乘）已删除。
// 三层手调模型整体作废，参数改由「均衡层 + 总调节层」决定，见文件内 annotations。

fun localPlaybackParamsFor(configuration: TtsConfiguration): AudioParams {
    val source = configuration.source as? PluginTtsSource
        ?: return AudioParams()
    // 12-06 重构：本机处理参数不再来自配置项/插件的手调值——
    // 语速由 SpeakerSpeedManager 拉平、音量由均衡+总音量接管、音高恒 1.0，
    // 因此这里恒返回默认值。保留 AudioParams 返回类型只为兼容调用方签名。
    return AudioParams()
}

/**
 * Resolves the exact three-layer parameter set used by normal playback and every preview.
 *
 * [pluginCache] 传入时（getAllTts 批量解析）直接取缓存，避免逐条配置查库；
 * 单条调用（预览/弹窗）不传则轻量单查。
 *
 * 注意：返回的 [ResolvedTtsPlayback.plugin] 是**无 code 的元数据副本**——
 * 09-07 OOM 实锤：此处曾用 SELECT * 全量查插件，5MB+ 插件 JS 撑爆 CursorWindow
 * 导致点击朗读即崩。需要 JS 源码的场景（引擎加载等）请走 pluginDao.getByPluginId。
 */
fun resolveTtsPlayback(
    entity: SystemTtsV2,
    pluginCache: Map<String, Plugin>? = null,
    pluginParamsOverride: AudioParams? = null,
): ResolvedTtsPlayback? {
    // 12-10：原第二个形参 globalParams 在函数体里一次都没用过（全局层的语速/音量/音高
    // 分别由 SpeakerSpeedManager / SpeakerOutputVolumeManager / SpeakerGlobalPitchTrim
    // 的 provider 施加），传进来的值纯属摆设——试听草稿也因此一直传不进全局层。
    // 现已删除形参；全局层的「草稿覆盖」改在试听链的 gain 计算处显式传入（见 TaggedTtsPreviewPlayer）。
    val dto = entity.config as? TtsConfigurationDTO ?: return null
    val plugin = when (val source = dto.source as? PluginTtsSource) {
        null -> null
        else -> pluginCache?.get(source.pluginId) ?: dbm.pluginDao.getMetaByPluginId(source.pluginId)
    }
    // ===== 12-09：三层手调恢复（用户令「形式和位置都不用变，改到拉平之后」）=====
    // 12-06 这里曾把 audioParams 一律清零（"去根"），副作用是：朗读与试听都经过本函数，
    // 于是配置项层的值**永远读成 1.0**——三层滑杆接了也不生效。
    // 现在改为原样带出，由 SpeakerRateComposer 在拉平之后相乘。
    // 安全性：旧手调值已由 LegacyAudioParamsCleaner V2 在启动时归 1.0（含 source 三项），
    // 不会出现「十二屑六年前的隐形老值生效」的情况；用户不动滑杆就等价于全 1.0。
    val finalParams = dto.audioParams

    val route = parameterRoute(
        pluginId = plugin?.pluginId.orEmpty(),
        legacySpeed = plugin?.pluginHandlesSpeed == true,
        legacyVolume = plugin?.pluginHandlesVolume == true,
        legacyPitch = plugin?.pluginHandlesPitch == true,
    )
    return ResolvedTtsPlayback(
        entity = entity,
        configuration = dto.toVO().copy(
            audioParams = finalParams,
            tag = entity,
            pluginHandlesSpeed = route.pluginSpeed,
            pluginHandlesVolume = route.pluginVolume,
            pluginHandlesPitch = route.pluginPitch,
            // 2026-11-15：把解析好的插件元数据回填进 source。
            // 此前 source.plugin 恒为 null，SpeechServiceFactory 每次都要回查 DB——
            // 而 getAllTts 已一次性查好 pluginMeta 缓存（见 TtsRepository），
            // 回填后朗读链与合成器都能直接读到 allowParallel，不必再查库。
            // 元数据查询的 code 是空串，不会把 5MB 插件 JS 拖进内存（09-07 OOM 教训）。
            // 12-09：试听草稿的「插件层」值在未保存时也要能听见——把 override 叠进注入的插件副本。
            // 配置项层走 dto.audioParams（草稿已写入手里的 systts），全局层以「已应用值」为准
            //（全局语速/音量来自 speedUserScale/volumeUserScale 的 provider，草稿态不覆盖，点应用后即生效）。
            source = (dto.source as? PluginTtsSource)?.let { src ->
                val withPlugin = if (plugin != null) src.copy(plugin = plugin) else src
                if (pluginParamsOverride != null && withPlugin.plugin != null)
                    withPlugin.copy(plugin = withPlugin.plugin!!.copy(
                        audioParams = pluginParamsOverride,
                    ))
                else withPlugin
            } ?: dto.source,
        ),
        plugin = plugin,
        pluginRoute = route,
    )
}

/**
 * Resolves the exact three-layer parameter set used by normal playback and every preview.
 */
