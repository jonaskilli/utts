package com.github.jing332.tts_server_android.compose.systts.list.ui

import android.content.Context
import com.github.jing332.common.utils.StringUtils.limitLength
import com.github.jing332.common.utils.toParamText
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.AudioParams
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.conf.finalAudioParams

class PluginDescriptor(
    val context: Context,
    val systemTts: SystemTtsV2,
    // 响应式插件名映射（来自 ViewModel 的插件表 Flow）；null 时回退同步查库（小场景可接受）
    // 列表渲染必须传非空映射：数据库允许主线程查询，逐卡片查库是大库滚动卡顿的实锤来源
    private val pluginNames: Map<String, String>? = null,
) : ItemDescriptor() {
    private val cfg = (systemTts.config as TtsConfigurationDTO)
    private val source: PluginTtsSource = cfg.source as PluginTtsSource

    companion object {
        // 插件名缓存：数千配置项的列表滚动/展开时每张卡片组合期同步查库会拖慢主线程。
        // 只缓存命中名（未启用的插件不缓存，恢复启用后可及时显示）；插件改名后重启刷新，列表卡片场景可接受
        private val nameCache = HashMap<String, String>()

        // 插件层音频参数缓存（同 nameCache 策略）：卡片显示"插件语速2.5"等层值用；
        // 插件参数被编辑后由调用方 invalidate 清空重查
        private val pluginParamsCache = HashMap<String, AudioParams>()

        /** 插件音频参数变化后调用（插件参数应用/插件更新），下次卡片重组重新查库 */
        fun invalidatePluginParamsCache(pluginId: String? = null) {
            synchronized(pluginParamsCache) {
                if (pluginId == null) pluginParamsCache.clear()
                else pluginParamsCache.remove(pluginId)
            }
        }
    }

    override val name: String = systemTts.displayName

    // 卡片信息行（12-06 五稿）：desc 与 bottom 不再各占一行，由 Item 合成一行
    // 「采样率 · voice id … 插件名」。desc 只负责 voice id（限 20 字符，用户定稿）；
    // bottom 只负责采样率段（裸 PCM 才有值，带音频头返回空串）。
    override val desc: String
        get() {
            // 12-06 曾把参数行整体撤除（当时三层下线）；12-09 恢复三层后参数行放回
            // 独立的 [audioParamsLine]，不再塞进 desc 的 <br>（卡片行是单行 HtmlText，会被截掉）。
            return source.voice.limitLength(20, "…")
        }

    /**
     * 卡片参数行「最终：语速x，音量y，音高z」= 配置项层 × 插件层 × 全局层。
     *
     * 与音频参数弹窗的终值行、日志发音人参数段**同一口径**（[finalAudioParams]）。
     * 全局层读的是现行「总调节」字段（speedUserScale/volumeUserScale/audioParamsPitch），
     * 不是已无消费方的 audioParamsSpeed/Volume —— 否则卡片会显示不生效的数。
     */
    override val audioParamsLine: String
        get() {
            val pluginParams = synchronized(pluginParamsCache) {
                // 轻量元数据查询：列表滚动首次命中逐插件触发，SELECT * 会把 5MB+ JS 读进 CursorWindow
                pluginParamsCache.getOrPut(source.pluginId) {
                    dbm.pluginDao.getMetaByPluginId(source.pluginId)?.audioParams ?: AudioParams()
                }
            }
            val p = finalAudioParams(cfg.audioParams, pluginParams)
            return context.getString(
                R.string.audio_params_final,
                p.speed.toParamText(),
                p.volume.toParamText(),
                p.pitch.toParamText(),
            )
        }

    override val bottom: String
        get() = formatString(context, cfg.audioFormat)

    override val type: String by lazy {
        if (pluginNames != null) {
            // 传了映射就完全不走 IO：映射来自插件表 Flow（含未启用插件），查不到即插件已删除
            pluginNames[source.pluginId]
                ?: context.getString(R.string.not_found_plugin, source.pluginId)
        } else {
            synchronized(nameCache) {
                nameCache[source.pluginId] ?: dbm.pluginDao.getEnabledName(source.pluginId)?.also {
                    nameCache[source.pluginId] = it
                } ?: context.getString(R.string.not_found_plugin, source.pluginId)
            }
        }
    }
    override val tagName: String = cfg.speechRule.tagName
    override val standby: Boolean = cfg.speechRule.isStandby
}
