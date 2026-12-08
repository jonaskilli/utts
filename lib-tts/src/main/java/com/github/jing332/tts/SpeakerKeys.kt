package com.github.jing332.tts

import com.github.jing332.database.entities.systts.source.LocalTtsSource
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.synthesizer.TtsConfiguration

/**
 * 响度均衡与语速均衡共用的「发音人 key」构造。
 *
 * 两个管理器原先各写一份同款拼键代码，是同一件事的两个副本——改一处漏一处就会
 * 出现「响度按音色A学、语速按音色A+B学」的错位。12-09 收拢到这里，唯一实现。
 *
 * ## 格式
 * - 插件：`plugin|<插件ID>|<音色标识>`
 * - 本地：`local|<引擎>|<音色>`
 * - 其它：`tts|<Source 类名>|<音色>`
 *
 * key 只用于「学习表按发音人分条」，**不随配置项（音量/语速滑杆）变化**——
 * 用户调一次滑杆就会生成新的 configId，若把 configId 无条件拼进 key，
 * 每次调参都会让学习数据从零开始。所以 configId 只在**音色标识退化**时才用（见下）。
 *
 * ## 为什么需要退化兜底（12-09 真机实锤）
 * 绝大多数插件上报的是真实音色 ID（`xclone_readin_c45e…`、`zh-CN-XiaoruiNeural`、
 * `523469581` 等），一个音色一个 key，互不干扰。
 * 但火山翻译（`translate.volcengine.com`）这条链**所有音色都上报 `voice=custom`**，
 * 真正区分音色的是 configId / displayName。若仍按 `plugin|插件|custom` 拼键：
 * - 娜塔莎 / 艾米丽 / 尼古拉斯 / 奎因 四个音色**抢同一行学习记录**（实测
 *   loudness_stats 里只剩一条、`发音人` 字段被最后写入的「奎因」覆盖）；
 * - 均衡按「一个发音人一条增益」算，四个音色被一刀切，落地散成 −17.9 ~ −21.9 dBFS；
 * - 该插件仅剩这一条记录，「同插件兄弟先验」也失效（排除自己后兄弟数 0）。
 * 因此 voice 退化成 custom / 空 / unknown 一类占位串时，补 `#cfg<configId>#<显示名>` 作区分。
 *
 * 分隔符用 `#` 而不是 `|`：两个管理器都用 `split('|')` / `substringBeforeLast('|')`
 * 解析插件段，音色标识里若出现 `|` 会让解析错位。
 */
object SpeakerKeys {

    /**
     * 视为「退化/占位」的音色标识（大小写不敏感）。
     * 命中其一 ⇒ 该字符串不携带音色信息，必须靠 configId/displayName 区分。
     */
    private val DEGENERATE_VOICE_IDS = setOf(
        "", "custom", "default", "none", "null", "unknown", "unknown1", "unknown2", "?", "0"
    )

    fun of(config: TtsConfiguration?): String {
        if (config == null) return "unknown"
        return when (val source = config.source) {
            is PluginTtsSource -> "plugin|${source.pluginId}|${pluginVoicePart(source, config)}"
            is LocalTtsSource -> "local|${source.engine}|${sanitize(source.voice)}"
            else -> "tts|${source.javaClass.simpleName}|${sanitize(source.voice)}"
        }
    }

    /**
     * 插件音色标识：正常情况下就是 `source.voice` 原样；
     * 退化时返回 `custom#cfg1794729588382#娜塔莎` 这种可区分形式。
     *
     * displayName 与 configId 都给：configId 更唯一（同一音色被建两份配置时也能分开），
     * displayName 让学习表可读、并且在 configId 缺失（0）时仍能区分。
     */
    private fun pluginVoicePart(source: PluginTtsSource, config: TtsConfiguration): String {
        val raw = source.voice.trim()
        if (raw.lowercase() !in DEGENERATE_VOICE_IDS) return sanitize(raw)

        val info = config.speechInfo
        val name = info.displayName.trim().ifEmpty { info.tagName.trim() }
        return buildString {
            append(if (raw.isEmpty()) "_" else raw)
            if (info.configId > 0L) append("#cfg").append(info.configId)
            if (name.isNotEmpty()) append('#').append(sanitize(name))
        }
    }

    /** 去掉会破坏 key 解析的字符（`|` 是分段符）。 */
    private fun sanitize(s: String?): String = s.orEmpty().trim().replace('|', '/')

    /**
     * 判断一条历史学习记录的 key 是否已经作废（该丢弃）。
     *
     * 判据：插件型 key 且音色段是退化占位串（`custom` / 空 / `unknown` 一类）。
     * 12-09 键兜底上线后，这类 key 再也拼不出来（新键带 `#cfg…`/`#显示名`），
     * 留着只会占「已学习 N 个发音人」的名额、并在每次写盘时被原样搬回去，
     * 所以加载时直接丢弃（幂等：清过一次就不会再有）。
     *
     * 只对 `plugin|` 前缀生效：`local|` / `tts|` 的音色串各引擎自定义，
     * 出现 `custom` 是正常的，不能误删。
     */
    fun isStaleKey(key: String): Boolean {
        if (!key.startsWith("plugin|")) return false
        val idx = key.lastIndexOf('|')
        if (idx < 0) return false
        return key.substring(idx + 1).trim().lowercase() in DEGENERATE_VOICE_IDS
    }
}
