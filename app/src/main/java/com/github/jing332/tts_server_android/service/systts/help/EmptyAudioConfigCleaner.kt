package com.github.jing332.tts_server_android.service.systts.help

import android.os.SystemClock
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.SpeechRuleIds
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.CachedEngineManager
import com.github.jing332.tts_server_android.service.systts.SystemTtsService
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * 空音频音色配置自动清理（12-21 用户令：确定是音色不出声时自动删配置项，不再手动试听确认）。
 *
 * ## 什么才算“确定”
 * 只认插件自己报的「服务端正常结束、但一个音频字节都没有」：
 *   `无音频数据 (Done)` / `未收到音频 (Done)`（可带 ` 音色=xxx` 后缀）。
 * 这个信号来自插件与中转服务的完整走通：WebSocket 建连 → StartTask → 服务端 TaskFinished /
 * status=2，最后由插件桥接层把零音频报上来。不是超时、断线、API 错误、变量没填、插件未适配。
 * 超时/WebSocket错误/API错误/`No data written` 等一律不在此列。
 *
 * 另外收紧了几道闸，宁可这次不删，不能误删：
 *  1. 报错消息里带的 pluginId 必须与当前配置项一致，且异常链里确实有 Rhino（插件 JS 桥接层）；
 *  2. 只删**已保存且库里完整音源（pluginId/voice/locale/参数/变量 data）仍然匹配**的配置项；
 *     试听草稿、试听广场/未保存音色不删；核对与删除在同一事务内完成；
 *  3. 同一个配置项要**两次独立请求**都出现该错误、首尾相隔 1–10 分钟才删
 *     （同一笔请求内部的重试只算一次；只连续两秒失败不算“一直报错”；
 *     失败状态 30 分钟过期，跨度超 10 分钟重新起算），中途成功出过非空音频就整项清零；
 *  4. 还要有**同一插件的另一个音色在本配置开始失败之后、最近 10 分钟内成功出声**作见证；
 *     同一插件的其他声音也报错/从未成功，则说明是插件或服务端整体问题，不删。
 * 另外，60 秒内如果有**别的配置项**也报同一错误，视为服务端/网络整体异常：清空全部失败计数
 * 并进入 2 分钟冷却期，冷却期内不计数、不删除。
 *
 * 删除收尾照抄角色页手动删配置项：删库 → 清引擎缓存 → 标签无启用配置时移除并重分角色 →
 * 刷新角色列表版本与 TTS 服务配置。只有删除确实发生时才通知，不误报。
 */
object EmptyAudioConfigCleaner {
    private val logger = KotlinLogging.logger("EmptyAudioCleaner")

    private const val REQUIRED_FAIL_WAVES = 2
    private const val MIN_FAIL_SPAN_MS = 60_000L
    private const val MAX_FAIL_SPAN_MS = 10 * 60_000L
    private const val FAIL_STATE_TTL_MS = 30 * 60_000L
    private const val SAME_ATTEMPT_DEDUPE_MS = 2_000L
    private const val MULTI_CONFIG_WINDOW_MS = 60_000L
    private const val MULTI_CONFIG_COOLDOWN_MS = 2 * 60_000L
    private const val WITNESS_WINDOW_MS = 10 * 60_000L

    /**
     * 插件正常结束但零音频的固定文案。
     * - `无音频数据 (Done)`：猫箱 / 豆包混音 / 剪映等中继插件；
     * - `未收到音频 (Done)`：通义千问插件（其 logger 打的是「无音频数据」，回调文案是另一句）。
     * 允许插件追加「音色=xxx」；末尾由 ScriptException 自动追加 `(pluginId#line)`。
     */
    private val doneNoAudioRegex = Regex(
        """^(?:无音频数据|未收到音频) \(Done\)(?: 音色=([^\s()]+))?(?: \(([^\s()#]+)#-?\d+\))?$"""
    )

    /**
     * 音源快照：删除核对与失败计数都必须绑定**完整**音源参数（不只 pluginId+voice）。
     * 试听编辑页的草稿可能同 id、同音色却改了 locale/data/语速等，草稿报错不能删库里的配置。
     * `plugin` 是运行时元数据（瞬态字段、查库前后可能不同），不纳入比较。
     */
    private data class SourceSnapshot(
        val pluginId: String,
        val voice: String,
        val locale: String,
        val isUiOnly: Boolean,
        val speed: Float,
        val volume: Float,
        val pitch: Float,
        val data: Map<String, String>,
    )

    private fun PluginTtsSource.snapshot() = SourceSnapshot(
        pluginId = pluginId,
        voice = voice,
        locale = locale,
        isUiOnly = isUiOnly,
        speed = speed,
        volume = volume,
        pitch = pitch,
        data = data.toMap(),
    )

    private data class Key(
        val configId: Long,
        val source: SourceSnapshot,
    )

    private data class FailState(
        var waves: Int = 0,
        var lastAttemptId: String = "",
        var lastFailAt: Long = 0L,
        var firstFailAt: Long = 0L,
    )

    private data class LastGood(
        val voice: String,
        val at: Long,
    )

    private val lock = Any()
    private val failStates = HashMap<Key, FailState>()

    /** configId -> 最近一次确定空音频失败时间；成功/删除后移除。用于识别多配置同时失败。 */
    private val recentFailByConfig = HashMap<Long, Long>()

    /** pluginId -> 最近一次成功出非空音频的音色与时间；用于“同插件别的音色正常”见证。 */
    private val lastGoodByPlugin = HashMap<String, LastGood>()

    /** 多配置同时报空音频后的整体冷却截止时间；期间所有失败不计数、不删除。 */
    private var cooldownUntil = 0L

    data class DeletedConfig(
        val displayName: String,
        val reassignedRoles: Int,
    )

    /**
     * 判断异常是否为上述“正常结束但零音频”，并核对其归属插件与音色。
     * 只看插件回调抛出的异常链，不扫截断日志，也不接受任何网络/超时/解码异常。
     */
    fun isDoneNoAudio(cause: Throwable?, expectedPluginId: String, expectedVoice: String): Boolean {
        if (expectedPluginId.isBlank() || expectedVoice.isBlank()) return false
        var cur = cause
        var depth = 0
        var sawRhino = false
        var matched = false
        while (cur != null && depth++ < 16) {
            val name = cur.javaClass.name
            val simple = cur.javaClass.simpleName
            // 网络类故障优先排除：前缀固定文案是对的也不行，链路本身断过就不叫“确定”。
            when {
                cur is java.net.UnknownHostException -> return false
                cur is java.net.ConnectException -> return false
                cur is java.net.SocketTimeoutException -> return false
                cur is java.net.SocketException -> return false
                cur is javax.net.ssl.SSLException -> return false
                simple == "NetUnknownHostException" -> return false
                simple == "NetConnectException" -> return false
                simple == "NetSocketTimeoutException" -> return false
                simple == "NetworkingException" -> return false
            }
            if (name.startsWith("org.mozilla.javascript")) sawRhino = true
            val msg = cur.message?.trim()
            if (msg != null) {
                val m = doneNoAudioRegex.matchEntire(msg)
                if (m != null) {
                    val errorVoice = m.groupValues[1]
                    val errorPlugin = m.groupValues[2]
                    // 有的插件/版本异常消息不带 `(pluginId#line)` 后缀；带了就必须对得上，
                    // 不带则仍由“异常链里必须有 Rhino（插件桥接层）”兜底。
                    if (errorPlugin.isNotEmpty() && errorPlugin != expectedPluginId) return false
                    if (errorVoice.isNotEmpty() && errorVoice != expectedVoice) return false
                    matched = true
                }
            }
            cur = cur.cause
        }
        return matched && sawRhino
    }

    /**
     * 正式朗读或试听失败时调用。
     *
     * @param attemptId 同一次逻辑请求的 id：正式朗读用 RequestPayload.reqId，试听用每次弹窗
     *   尝试的代次；内部自动重试沿用同一值，不重复计数。空串时退回时间间隔去重。
     * @return 真的删除发生时返回被删配置项信息，否则 null。
     */
    fun onFailure(
        configId: Long,
        source: PluginTtsSource?,
        cause: Throwable?,
        attemptId: String,
    ): DeletedConfig? {
        if (configId == 0L || source == null) return null
        val snapshot = source.snapshot()
        val pluginId = snapshot.pluginId
        val voice = snapshot.voice
        if (pluginId.isBlank() || voice.isBlank()) return null
        if (!isDoneNoAudio(cause, pluginId, voice)) return null

        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            prune(now)
            val key = Key(configId, snapshot)

            // 多配置同时空音频后的冷却期：整体异常未排除前不计数、不删除；
            // 仍记录本次失败，若冷却期内多个配置继续失败会把冷却期继续顺延。
            if (now < cooldownUntil) {
                recentFailByConfig[configId] = now
                logger.warn {
                    "空音频失败（配置 $configId, 插件 $pluginId, 音色 $voice）被跳过：" +
                        "处于整体异常冷却期（剩余 ${cooldownUntil - now}ms）"
                }
                return null
            }

            val state = failStates[key]
            if (state != null) {
                if (attemptId.isNotBlank() && state.lastAttemptId == attemptId) return null
                if (now - state.lastFailAt < SAME_ATTEMPT_DEDUPE_MS) return null
            }

            // 别的配置项近期也报同样错误 → 整体异常，本次不计数也不删，
            // 并清掉所有旧失败计数、进入冷却期（防止 60 秒窗口滑过后带旧计数被删）。
            val otherFailed = recentFailByConfig.any {
                it.key != configId && now - it.value < MULTI_CONFIG_WINDOW_MS
            }
            recentFailByConfig[configId] = now
            if (otherFailed) {
                failStates.clear()
                cooldownUntil = now + MULTI_CONFIG_COOLDOWN_MS
                logger.warn {
                    "空音频失败（配置 $configId, 插件 $pluginId, 音色 $voice）被跳过：" +
                        "60 秒内有其他配置项也报空音频，疑似服务端/网络整体异常；" +
                        "清空失败计数并冷却 ${MULTI_CONFIG_COOLDOWN_MS}ms"
                }
                return null
            }

            val ns = state ?: FailState()
            if (state == null) ns.firstFailAt = now
            // 只认“持续报错”：跨度超过 MAX_FAIL_SPAN_MS 的孤立旧失败不与本次拼接，
            // 以本次失败作为新窗口起点重新计数（随后还要再过 1 分钟且再失败一次）。
            if (state != null && now - ns.firstFailAt > MAX_FAIL_SPAN_MS) {
                ns.waves = 0
                ns.firstFailAt = now
            }
            ns.waves++
            ns.lastAttemptId = attemptId
            ns.lastFailAt = now
            failStates[key] = ns
            logger.info {
                "空音频配置失败计数：${ns.waves}/$REQUIRED_FAIL_WAVES " +
                    "（配置 $configId, 插件 $pluginId, 音色 $voice）"
            }
            if (ns.waves < REQUIRED_FAIL_WAVES) return null

            // “一直报错”要跨时间：两笔瞬时失败不算，至少持续 1 分钟再考虑删。
            if (now - ns.firstFailAt < MIN_FAIL_SPAN_MS) {
                logger.info {
                    "空音频配置（配置 $configId, 插件 $pluginId, 音色 $voice）已失败 " +
                        "${ns.waves} 次，但持续 ${now - ns.firstFailAt}ms 不足 " +
                        "${MIN_FAIL_SPAN_MS}ms，暂不自动删除"
                }
                return null
            }

            // 见证闸：同一插件有别的音色**在本配置开始持续失败之后**成功出过非空音频，
            // 才说明“就这个声音坏了”。早于 firstFailAt 的旧成功不能替整体故障背书。
            val good = lastGoodByPlugin[pluginId]
            val witnessed = good != null &&
                good.voice != voice &&
                good.at > ns.firstFailAt &&
                now - good.at <= WITNESS_WINDOW_MS
            if (!witnessed) {
                logger.warn {
                    "空音频配置（配置 $configId, 插件 $pluginId, 音色 $voice）达到删除次数，" +
                        "但该插件在本次失败期间没有其他音色成功出声，暂不自动删除"
                }
                return null
            }

            // 清理失败不能把异常带进朗读/试听的主链路；宁可本次不删，也不影响播报。
            return runCatching { deleteIfStillMatches(key) }.onFailure { e ->
                logger.error(e) { "自动删除空音频配置 ${key.configId} 时出错" }
            }.getOrNull()
        }
    }

    /**
     * 成功出过非空音频时调用：清零该配置的失败计数，并记下该插件有可用音色作见证。
     * 试听/朗读都走这里；空音频（size=0）不算成功，不能拿来清零。
     */
    fun onAudioSuccess(configId: Long, source: PluginTtsSource?) {
        if (source == null) return
        val snapshot = source.snapshot()
        val pluginId = snapshot.pluginId
        val voice = snapshot.voice
        if (pluginId.isBlank() || voice.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            lastGoodByPlugin[pluginId] = LastGood(voice, now)
            if (configId != 0L) {
                // 同一配置项无论之前失败时是哪份草稿/音源快照，成功一次就整项清零；
                // 避免“改了参数成功后又改回旧快照，旧失败计数续上”。
                failStates.keys.removeAll { it.configId == configId }
                recentFailByConfig.remove(configId)
            }
        }
    }

    private fun prune(now: Long) {
        recentFailByConfig.entries.removeAll { now - it.value >= MULTI_CONFIG_WINDOW_MS }
        // 失败计数有 TTL：数月前失败一次留下的 waves=1 不能与很久以后的一次失败拼成“两次”。
        failStates.entries.removeAll { now - it.value.lastFailAt > FAIL_STATE_TTL_MS }
        lastGoodByPlugin.entries.removeAll { now - it.value.at > WITNESS_WINDOW_MS }
    }

    /** 调用方已持有 [lock]。删前重新核对库里的配置项仍是同一插件同一音色。 */
    private fun deleteIfStillMatches(key: Key): DeletedConfig? {
        // 查库、核对完整音源、按 id 删除放进同一事务：避免“刚核对完就被界面保存成正常音色、
        // 随后仍按旧核对结果删掉更新后的行”。
        var foundEntry: SystemTtsV2? = null
        var foundSource: PluginTtsSource? = null
        var mismatch = false
        dbm.runInTransaction {
            // DAO 声明 get 非空，但 Room 查不到行时实际会返回 null；显式标注可空以消除
            // “elvis always returns left”警告，同时保住查不到时的兜底。
            val entry: SystemTtsV2? = dbm.systemTtsV2.get(key.configId)
            if (entry == null) return@runInTransaction
            val dto = entry.config as? TtsConfigurationDTO
            val dbSource = dto?.source as? PluginTtsSource
            if (dto == null || dbSource == null || dbSource.snapshot() != key.source) {
                mismatch = true
                return@runInTransaction
            }
            dbm.systemTtsV2.delete(entry)
            foundEntry = entry
            foundSource = dbSource
        }
        val entry = foundEntry
        val dbSource = foundSource
        if (entry == null || dbSource == null) {
            logger.warn {
                if (mismatch) {
                    "空音频配置 ${key.configId} 删除前核对失败：库中插件/音色/变量等完整音源已变化，取消删除"
                } else {
                    "空音频配置 ${key.configId} 删除前核对失败：库中已不存在该配置，取消删除"
                }
            }
            failStates.remove(key)
            return null
        }

        val tag = (entry.config as? TtsConfigurationDTO)?.speechRule?.tag ?: ""
        runCatching { CachedEngineManager.removeEngine(dbSource) }

        var reassigned = 0
        if (tag.isNotBlank()) {
            // 库里的配置项已经删掉，后续角色池/重分即使失败也不能反过来让调用方以为没删。
            runCatching {
                val stillEnabled = dbm.systemTtsV2.allEnabled.any { item ->
                    val d = item.config as? TtsConfigurationDTO ?: return@any false
                    d.speechRule.tag == tag
                }
                if (!stillEnabled) {
                    CharacterRecordsFile.removeFromPool(SpeechRuleIds.RULE_ID, tag)
                    val enabledTags = dbm.systemTtsV2.allEnabled.mapNotNull { item ->
                        (item.config as? TtsConfigurationDTO)?.speechRule?.tag
                            ?.takeIf { it.isNotEmpty() }
                    }.toSet()
                    reassigned = CharacterRecordsFile.reassignVoicesForTag(
                        SpeechRuleIds.RULE_ID, tag, enabledTags
                    )
                    if (reassigned > 0) {
                        // 角色列表收集 version：不通知的话，文件已重分但列表仍显示旧标签。
                        InvalidVoiceReassigner.markRoleDataChanged()
                    }
                }
            }.onFailure { e ->
                logger.error(e) { "空音频配置 ${key.configId} 已删除，但角色池/重分收尾失败" }
            }
        }

        failStates.remove(key)
        if (failStates.keys.none { it.configId == key.configId }) {
            recentFailByConfig.remove(key.configId)
        }
        runCatching { SystemTtsService.notifyUpdateConfig() }
        logger.info {
            "已自动删除空音频配置项「${entry.displayName}」（id=${entry.id}, " +
                "插件=${key.source.pluginId}, 音色=${key.source.voice}, 重分角色=$reassigned）"
        }
        return DeletedConfig(entry.displayName, reassigned)
    }
}
