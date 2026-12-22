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
 * ## 12-22 起：主键只剩音色标识（去掉插件 ID 前缀）
 *
 * 旧格式是 `plugin|<插件ID>|<音色标识>`，插件 ID 进主键带来一个真实的数据丢失：
 * 插件作者只要改动 ID（改版本号/加后缀/换命名），同一个音色的学习记录就整体变成孤儿。
 * 真机实锤（12-22 用户两库全量数据）：`ai.breezeblue.tts` 2 条与
 * `ai.breezeblue.tts.pro` 12 条**同时存在**——同一个插件改过一次 ID，学习数据被劈成两半；
 * 另有 `readin.official.zhcn.54.…20260817`、`peiyin.xunfei.cm.officialcn348.…20260703`
 * 这类把版本号/日期写进 ID 的形态，下次发版必然再劈一次。
 *
 * 为什么不担心跨插件同名撞车（实测而非推测）：两库 427 + 377 条记录里，
 * 音色标识段**零重复**（唯一 427 / 唯一 377，跨插件同 voice 冲突 0 条）。
 * 各家音色 ID 自带命名空间（`zh_male_xxx_bigtts`、`ICL_xxx`、`xclone_xxx`、
 * `prompt_xxx`、`zh-CN-XxxNeural`），本来就全局唯一。
 * 且即便将来真撞上，那通常就是同一家引擎的同一个音色被两个插件转发，
 * 合并学习值本就是对的。
 *
 * 插件 ID 没有丢：改由 [pluginIdOf] 单独提供，作为学习记录的附属字段保存，
 * 只服务「同插件兄弟音色先验」这类分组用途，不再参与主键。
 *
 * ## 退化兜底（12-09 真机实锤，仍然有效）
 * 绝大多数插件上报的是真实音色 ID，一个音色一个 key，互不干扰。
 * 但火山翻译（`translate.volcengine.com`）这条链**所有音色都上报 `voice=custom`**
 * （真机现存 52 条），真正区分音色的是 configId / displayName。若仍按 `custom` 拼键：
 * - 娜塔莎 / 艾米丽 / 尼古拉斯 / 奎因 四个音色**抢同一行学习记录**（实测
 *   loudness_stats 里只剩一条、`发音人` 字段被最后写入的「奎因」覆盖）；
 * - 均衡按「一个发音人一条增益」算，四个音色被一刀切，落地散成 −17.9 ~ −21.9 dBFS；
 * - 该插件仅剩这一条记录，「同插件兄弟先验」也失效（排除自己后兄弟数 0）。
 * 因此 voice 退化成 custom / 空 / unknown 一类占位串时，补 `#cfg<configId>#<显示名>` 作区分。
 *
 * ## 后缀分隔符用 `#`（不是旧的 `|`）
 * `#` 不会与历史 `plugin|…|…` 格式混淆：迁移时**只要 key 里还有 `|` 就一定是旧格式**，
 * 迁移完写回的是纯 voice，形如 `custom#cfg1794729588382#娜塔莎`。
 */
object SpeakerKeys {

    /**
     * 视为「退化/占位」的音色标识（大小写不敏感）。
     * 命中其一 ⇒ 该字符串不携带音色信息，必须靠 configId/displayName 区分。
     */
    private val DEGENERATE_VOICE_IDS = setOf(
        "", "custom", "default", "none", "null", "unknown", "unknown1", "unknown2", "?", "0"
    )

    /**
     * 学习表主键 = 音色标识本身（退化时带上 `#cfg…#显示名` 后缀）。
     *
     * 不随插件 ID、插件版本、音量/语速滑杆、显示名变化——只随「换了个音色」变化。
     */
    fun of(config: TtsConfiguration?): String {
        if (config == null) return "unknown"
        return when (val source = config.source) {
            is PluginTtsSource -> pluginVoicePart(source, config)
            is LocalTtsSource -> voicePart(source.voice, config)
            else -> voicePart(source.voice, config)
        }
    }

    /**
     * 插件 ID（非插件返回空串）。
     *
     * **只用于分组与日志，不进主键**：可服务「同插件兄弟音色先验」，
     * 也能在日志里看出这条学习记录出自哪个插件。插件 ID 变了只影响这个字段，
     * 学习数据照旧按音色认领，不会再断档。
     */
    fun pluginIdOf(config: TtsConfiguration?): String =
        (config?.source as? PluginTtsSource)?.pluginId.orEmpty()

    /**
     * 插件音色标识：正常情况下就是 `source.voice` 原样；
     * 退化时返回 `custom#cfg1794729588382#娜塔莎` 这种可区分形式。
     */
    private fun pluginVoicePart(source: PluginTtsSource, config: TtsConfiguration): String =
        voicePart(source.voice, config)

    /**
     * 音色段构造（插件/本地/其它共用）。
     *
     * displayName 与 configId 都给：configId 更唯一（同一音色被建两份配置时也能分开），
     * displayName 让学习表可读、并且在 configId 缺失（0）时仍能区分。
     */
    private fun voicePart(rawVoice: String?, config: TtsConfiguration): String {
        val raw = rawVoice.orEmpty().trim()
        if (raw.lowercase() !in DEGENERATE_VOICE_IDS) return sanitize(raw)

        val info = config.speechInfo
        val name = info.displayName.trim().ifEmpty { info.tagName.trim() }
        return buildString {
            append(if (raw.isEmpty()) "_" else raw)
            if (info.configId > 0L) append("#cfg").append(info.configId)
            if (name.isNotEmpty()) append('#').append(sanitize(name))
        }
    }

    /** 去掉会破坏展示的字符（`|` 是**旧格式**的分段符，留着会让迁移判据误判）。 */
    private fun sanitize(s: String?): String = s.orEmpty().trim().replace('|', '/')

    /** key 是否为「旧格式」（`plugin|插件ID|音色` / `local|引擎|音色`），迁移判据。 */
    fun isLegacyKey(key: String): Boolean = key.contains('|')

    /**
     * 从旧格式 key 中取音色段（`plugin|X|voice` → `voice`）。
     * 新格式原样返回；无 `|` 时不可能切出空串而丢数据。
     */
    fun voiceOfAny(key: String): String {
        val idx = key.lastIndexOf('|')
        return if (idx >= 0 && idx < key.length - 1) key.substring(idx + 1) else key
    }

    /** 从旧格式 key 中取插件 ID（`plugin|X|voice` → `X`）；非插件或新格式返回空串。 */
    fun pluginIdOfAny(key: String): String {
        if (!key.startsWith("plugin|")) return ""
        val parts = key.split('|')
        return parts.getOrNull(1).orEmpty()
    }

    /**
     * 判断一条历史学习记录的 key 是否已经作废（该丢弃）。
     *
     * 判据：音色段是退化占位串（`custom` / 空 / `unknown` 一类）**且未带 `#` 兜底后缀**。
     * 12-09 键兜底上线后，这类 key 再也拼不出来（新键带 `#cfg…`/`#显示名`），
     * 留着只会占「已学习 N 个发音人」的名额、并在每次写盘时被原样搬回去，
     * 所以加载时直接丢弃（幂等：清过一次就不会再有）。
     *
     * 兼容两种格式：旧 key 先剥掉 `plugin|X|` 前缀再判，新 key 直接判。
     */
    fun isStaleKey(key: String): Boolean = isDegenerateVoicePart(voiceOfAny(key))

    /**
     * 判断音色段是否为「**未兜底的**退化占位串」（12-12 加，供坍缩告警用）。
     *
     * 判据必须**先排除已兜底的形态**：
     *   退化时 [voicePart] 会补成 `custom#cfg1794729588382#娜塔莎`——这种 key
     *   **带 configId/显示名，已经能区分不同配置了**，是兜底生效后的正确形态，不该告警。
     *   只有**光秃秃的** `custom` / `""` / `unknown`（不含 `#`）才是「多条配置真的混在一条」。
     *
     * 例：
     *   "zh_female_vv_uranus_bigtts"          → false（真实 ID，多配置共用是合法的）
     *   "custom#cfg1794729588382#娜塔莎"      → false（已兜底，可区分）
     *   "custom"                              → true （真坍缩：无法区分音色）
     *   ""                                    → true
     *
     * @return true 表示该段是不带音色信息、且未加区分后缀的占位串
     */
    fun isDegenerateVoicePart(voicePart: String?): Boolean {
        val raw = voicePart.orEmpty().trim()
        // 含 `#` ⇒ 已补过 configId/显示名，能区分，不算坍缩
        if (raw.contains('#')) return false
        return raw.lowercase() in DEGENERATE_VOICE_IDS
    }
}
