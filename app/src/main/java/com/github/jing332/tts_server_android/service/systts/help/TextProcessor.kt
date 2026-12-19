package com.github.jing332.tts_server_android.service.systts.help

import android.content.Context
import com.github.jing332.common.utils.StringUtils
import com.github.jing332.database.constants.ReplaceExecution
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.SpeechRuleInfo
import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.tts.ConfigType
import com.github.jing332.tts.error.TextProcessorError
import com.github.jing332.tts.synthesizer.ITextProcessor
import com.github.jing332.tts.synthesizer.TextSegment
import com.github.jing332.tts.synthesizer.TtsConfiguration
import com.github.jing332.script.runtime.console.Console
import com.github.jing332.tts_server_android.conf.SystemTtsConfig
import com.github.jing332.tts_server_android.model.rhino.speech_rule.SpeechRuleEngine
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.random.Random
import com.github.jing332.database.entities.systts.SpeechRuleIds

class TextProcessor : ITextProcessor {
    companion object {
        private val logger = KotlinLogging.logger { this::class.java.name }
    }

    private var isMultiVoice: Boolean = false

    private val isSplitSentence: Boolean
        get() = SystemTtsConfig.isSplitEnabled.value

    private val isReplaceEnabled: Boolean
        get() = SystemTtsConfig.isReplaceEnabled.value

    private lateinit var engine: SpeechRuleEngine

    /**
     * 11-18：规则引擎复用签名（ruleId|id|version|code.hashCode）。
     *
     * 背景（真机 14:31 实锤）：任何配置广播（改发音人/批量标签/启用开关…）都会
     * `SystemTtsService.initManager()` → `MixSynthesizer.init()` → 本函数，
     * 以前这里**无条件** `SpeechRuleEngine(...)` + `eval()`。规则 JS 的全部内存态
     * 随之一并清零：慢钥暂停期、加赛统计、角色/密钥缓存、轮换索引，以及
     * `BOOK_CHAPTER_LOGGED`（表现为章节半中央又打一条【书章就绪】）。
     *
     * 现在：签名没变就复用引擎，只刷新发音人配置；规则被编辑/导入/换用
     * （sig 变化）才重建。配置变更仍会即时生效——配置是每次 [init] 重新读进
     * [configs] 的，规则在 handleText 时从入参拿。
     */
    private var engineRuleSig: String = ""

    private val textReplacer = TextReplacer()

    private var configs: List<TtsConfiguration> = emptyList()
    private var speechRules: List<SpeechRuleInfo> = emptyList()
    private val random by lazy { Random(System.currentTimeMillis()) }

    override fun init(
        context: Context,
        configs: Map<Long, TtsConfiguration>,
    ): Result<Unit, TextProcessorError> {
        isMultiVoice = SystemTtsConfig.isMultiVoiceEnabled.value
        logger.debug { "isMultiVoice=$isMultiVoice, configs.size=${configs.size}" }
        if (isMultiVoice) {
            // 11-17 支线规则（用户令）：不再写死 mingwuyan，改为「取当前启用的那条规则」。
            // 规则表本身仍是全局只允许启用一条（SpeechRuleManagerScreen 里启用即停用其它），
            // 所以这里 firstOrNull 的结果唯一，且与界面上的开关一致。
            // 每次合成初始化都会走这里 → 用户切规则后下一笔合成立即生效，无需重启。
            val speechRule = dbm.speechRuleDao.allEnabled.firstOrNull()
                ?: return Err(TextProcessorError.MissingRule(SpeechRuleIds.RULE_ID))
            // 同步给全局：角色记录/发音人池/密钥等目录（SpeechRuleIds.DATA_DIR）跟着这条规则走，
            // 两条支线的数据互不覆盖。
            SpeechRuleIds.refresh(speechRule.ruleId)

            // 12-19 用户令「以后标签失效立马就重新分配」：每笔合成前确定性扫一遍角色表，
            // 把失效标签（启用配置里已经没有的 tag）按同类别改绑到有效发音人并写回磁盘，
            // 再让下面的 reloadCharacterRecords 读进去。这样即便 Room 表失效通知没送到
            // （节流、进程刚起、写库路径不经通知），朗读也不会拿失效标签去匹配、掉到兜底声。
            //
            // 为什么放这里：这是朗读链唯一必经的初始化入口，且下一行就会重读角色记录，
            // 改完立刻生效。扫描口径与角色列表 ⚠ 判据同源（全部启用配置的 tag）。
            runCatching {
                val enabledTags = configs.values.mapNotNull { it.speechInfo.tag.trim().takeIf { t -> t.isNotEmpty() } }
                InvalidVoiceReassigner.reassignNow(enabledTags, notify = false, force = true)
            }.onFailure {
                logger.warn { "失效标签重分配（合成前检查）失败: ${it.message}" }
            }
            // 11-18（用户令「引擎没变就复用」）：签名未变不重建，保住规则内存态。
            // 签名含 code.hashCode()：规则内容被编辑后必换，避免跑着旧字节码。
            val ruleSig = speechRule.ruleId + "|" + speechRule.id + "|" + speechRule.version +
                "|" + speechRule.code.hashCode()
            // 11-18（用户令）：复用前必须先让规则重读角色记录。
            // App 的角色管理页 / 换声面板直接写 characterRecords.json，规则只在 eval 时
            // loadRecords() 一次；不重读就既不同步还会覆盖用户刚改的记录（用户原话
            // 「前台更换发音人是要跟角色列表实时同步的，角色列表要实时反应」）。
            // 规则没这个钩子（v1.7.31 及更早）或重读失败 → 回退重建，老行为一字不变。
            val canReuse = ruleSig == engineRuleSig && this::engine.isInitialized &&
                runCatching { engine.reloadCharacterRecords() }.getOrDefault(false)
            if (canReuse) {
                logger.debug { "speechRule reused + 角色记录已重读（保留慢钥/加赛/书章内存态）: ruleId=${speechRule.ruleId}, name=${speechRule.name}" }
            } else {
                logger.debug { "speechRule loaded: ruleId=${speechRule.ruleId}, name=${speechRule.name}" }
                engine = SpeechRuleEngine(context, speechRule)
                // 必须在 eval() 之前设置 console，否则 JavaScript 绑定的是默认 Console
                logger.debug { "Before setting console: source=${engine.console.source}" }
                engine.console = Console(Console.LogSource.SPEECH_RULE)
                logger.debug { "After setting console: source=${engine.console.source}" }
                engine.eval()
                engineRuleSig = ruleSig
            }
            this.configs =
                configs.entries.map { entry ->
                    val cfg = entry.value
                    // 方案B：从 SystemTtsV2(即 cfg.tag) 取 displayName，从 source 取底层 voice
                    // 填入 SpeechRuleInfo，供 handleText 传给 JS 做发音人同步与校验
                    val systts = cfg.tag as? SystemTtsV2
                    cfg.copy(
                        speechInfo = cfg.speechInfo.copy(
                            configId = entry.key,
                            voice = cfg.source.voice,
                            displayName = systts?.displayName ?: ""
                        )
                    )
                }
            speechRules = this.configs.map { it.speechInfo }
        } else {
            this.configs = configs.values.toList()
            if (this.configs.isEmpty())
                return Err(TextProcessorError.MissingConfig(ConfigType.SINGLE_VOICE))
        }

        loadReplacer()
        return Ok(Unit)
    }

    fun loadReplacer() {
        textReplacer.load()
    }

    private fun splitText(text: String): List<String> {
        return if (!isSplitSentence) listOf(text)
        else if (isMultiVoice) {
            try {
                engine.splitText(text).map { it.toString() }
            } catch (_: NoSuchMethodException) {
                StringUtils.splitSentences(text)
            }
        } else {
            StringUtils.splitSentences(text)
        }
    }

    private fun replace(text: String, @ReplaceExecution execution: Int): String {
        return if (isReplaceEnabled)
            textReplacer.replace(text, execution)
        else
            text
    }

    override fun process(
        text: String,
        presetConfig: TtsConfiguration?,
        // 11-14：段落位置（用户令「每个请求音频日志都标 1/5」）。U阅每段一次请求，
        // 本笔的 (paraIndex, paraTotal) 原样挂到产出的每个 TextSegment——
        // 规则分析可能把一段拆成多句（多角色），它们同属一个段落，段号相同。
        // 默认 -1/0 = 调用方没带（旧版/第三方），透传后落盘渲染自然跳过。
        // ⚠️ override 不能带默认值（Kotlin 规则，CI 实锤 120:26），默认值由接口声明。
        paraIndex: Int,
        paraTotal: Int,
        // 12-11（根治串书第 1 步）：本笔书名，透传给朗读规则
        //（规则据此决定角色表槽位与落盘文件，不再读共享 data.json 判「当前书」）。
        bookName: String,
    ): Result<List<TextSegment>, TextProcessorError> {
        val resultList = mutableListOf<TextSegment>()
        val replacedText = replace(text, ReplaceExecution.BEFORE)

        fun add(vararg fragments: TextSegment) {
            fragments.forEach { f ->
                // 书/章（v1.7）必须原样带过去：这里重建 TextSegment 时漏一个字段，
                // 日志里就整条链都拿不到书章（add 是唯一出口，所有片段都经它）
                resultList.add(
                    TextSegment(
                        text = replace(f.text, ReplaceExecution.AFTER),
                        tts = f.tts,
                        roleName = f.roleName,
                        bookName = f.bookName,
                        chapterTitle = f.chapterTitle,
                        paraIndex = paraIndex,
                        paraTotal = paraTotal,
                    )
                )
            }
        }

        fun splitAndAdd(
            text: String,
            config: TtsConfiguration,
            roleName: String = "",
            bookName: String = "",
            chapterTitle: String = "",
        ) {
            splitText(text).forEach {
                add(
                    TextSegment(
                        text = it,
                        tts = config,
                        roleName = roleName,
                        bookName = bookName,
                        chapterTitle = chapterTitle,
                    )
                )
            }
        }

        try {

            if (presetConfig != null) {
                splitAndAdd(replacedText, presetConfig)
            } else if (isMultiVoice) {
                // 加赛（慢钥不硬切）对播放请求一律开启——预热已删，不存在「后台备货」口径
                val fragments = engine.handleText(replacedText, speechRules, bookName = bookName)

                fragments.forEach { txtWithTag ->
                    if (txtWithTag.text.isNotBlank()) {
                        val effectiveTag = txtWithTag.tag

                        val sameTagList = configs.filter {
                            !it.speechInfo.isStandby && it.speechInfo.tag == effectiveTag
                        }
                        val configFromId =
                            sameTagList.find { it.speechInfo.configId == txtWithTag.id }

                        // 匹配链：精确 ID > 同 tag > 同 voice。**到此为止，不再兜底**。
                        //
                        // ## 11-10 用户令：删掉「全库随机」这一层
                        //
                        // 原第四层是 `?: configs.randomOrNull(random)` ——从**所有已启用配置**
                        // 里随机挑一个。它在 forEach 内部执行，于是同一篇文章里
                        // **每一句旁白都各自随机一次、每句换一个声**，整库轮着读，
                        // 用户听感是「其余所有声音挨个读一遍，非常乱」。
                        //
                        // 用户定稿：「不给它兜底了，旁白没启用就直接停、报个错就行，
                        // 其他 tag 也一样」——宁可整段不读并显式报错，也不要跨类乱借声音。
                        // 报错经 MissingConfig 走到 SystemTtsService.handleTextProcessorError，
                        // 有 Toast + 日志，用户看得到是哪个 tag 缺配置，而不是默默念错。
                        //
                        // ⚠️ 角色管理里的「同类别自动分配」(CharacterRecordsFile.pickCategoryVoice)
                        // 是**改绑时**的动作，与朗读期匹配无关，保持原样不动。
                        val config = configFromId
                            ?: sameTagList.randomOrNull(random)
                            ?: configs.filter {
                                !it.speechInfo.isStandby && it.speechInfo.voice == effectiveTag
                            }.randomOrNull(random)
                            ?: return Err(
                                TextProcessorError.MissingConfig(
                                    ConfigType.TAG,
                                    "tag=${effectiveTag}, id=${txtWithTag.id}"
                                )
                            )
                        // 书/章取规则 v1.7 返回的字段（旧规则为空串，后续按无书章处理）
                        splitAndAdd(
                            txtWithTag.text, config, txtWithTag.roleName,
                            txtWithTag.bookName, txtWithTag.chapterTitle,
                        )
                    }
                }
            } else {
                val singleVoice = configs.randomOrNull(random) ?: return Err(
                    TextProcessorError.MissingConfig(
                        ConfigType.SINGLE_VOICE, "single voice"
                    )
                )
                splitAndAdd(replacedText, singleVoice)
            }
        } catch (e: UninitializedPropertyAccessException) {
            return Err(TextProcessorError.Initialization)
        } catch (e: Exception) {
            return Err(TextProcessorError.HandleText(e))
        }

        // ===== 12-10（用户令「一段被切成三笔，段号都是 47/100 不合适，47 后要加序号」）=====
        // 笔序**必须在这里打**，不能只在 lib-tts 的 TextProcessor 里打：
        // 运行时 `SystemTtsService` 用本类覆盖了 `textProcessor`（initManager 里
        // `textProcessor = mTextProcessor`），lib 那份**根本不会被执行**——
        // 12-10 复核实锤：只改 lib 的话 paraSeq 真机恒 0，功能一次都不生效。
        //
        // 口径：resultList 是本次请求的全部片段，顺序即下游发请求的顺序
        // （splitAndAdd/加赛都只往它尾部追加）；空白片段下游会被
        // `filterNot { it.text.isBlank() }` 滤掉（AbstractMixSynthesizer.textProcess），
        // 所以计数也跳过空白，否则笔序会跳号（出现 47（1）→47（3）这种）。
        val penTotal = resultList.count { it.text.isNotBlank() }
        if (penTotal <= 1) return Ok(resultList)   // 单笔段不打号：日志仍显示「47/100」
        var penNo = 0
        return Ok(
            resultList.map {
                if (it.text.isBlank()) it
                else it.copy(paraSeq = ++penNo, paraSeqTotal = penTotal)
            }
        )
    }
}