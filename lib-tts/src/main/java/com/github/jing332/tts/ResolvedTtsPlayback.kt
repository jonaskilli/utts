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
    val route = parameterRoute(
        pluginId = source.pluginId,
        legacySpeed = configuration.pluginHandlesSpeed,
        legacyVolume = configuration.pluginHandlesVolume,
        legacyPitch = configuration.pluginHandlesPitch,
    )
    return configuration.audioParams.copy(
        speed = if (route.pluginSpeed) 1f else configuration.audioParams.speed,
        volume = if (route.pluginVolume) 1f else configuration.audioParams.volume,
        pitch = if (route.pluginPitch) 1f else configuration.audioParams.pitch,
    )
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
    globalParams: AudioParams,
    pluginCache: Map<String, Plugin>? = null,
    pluginParamsOverride: AudioParams? = null,
): ResolvedTtsPlayback? {
    val dto = entity.config as? TtsConfigurationDTO ?: return null
    val plugin = when (val source = dto.source as? PluginTtsSource) {
        null -> null
        else -> pluginCache?.get(source.pluginId) ?: dbm.pluginDao.getMetaByPluginId(source.pluginId)
    }
    // ===== 12-06 重构：三层相乘模型作废 =====
    // 旧：插件层 × 配置项层 × 全局层，三层全靠用户手调（这就是"到处能调"的来源）。
    // 新：语速/音量/音高都不再从这三层取值——
    //   语速 → SpeakerSpeedManager（拉平 × 总调节）
    //   音量 → 响度均衡（拉平）+ SpeakerOutputVolumeManager（总音量，拉平之后）
    //   音高 → 恒 1.0
    // 保留 AudioParams 结构只是为了 Room schema 兼容（内嵌列不能删），值不再参与计算。
    val finalParams = AudioParams()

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
            source = (dto.source as? PluginTtsSource)?.let { if (plugin != null) it.copy(plugin = plugin) else it }
                ?: dto.source,
        ),
        plugin = plugin,
        pluginRoute = route,
    )
}

/**
 * Resolves the exact three-layer parameter set used by normal playback and every preview.
 */
