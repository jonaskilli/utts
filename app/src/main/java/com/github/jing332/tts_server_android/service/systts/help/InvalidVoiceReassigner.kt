package com.github.jing332.tts_server_android.service.systts.help

import android.content.Context
import androidx.room.InvalidationTracker
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.SpeechRuleIds
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.app
import com.github.jing332.tts_server_android.compose.MultiLineToast
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 失效标签即时重分配（12-17 用户令）。
 *
 * ## 要解决的问题
 * 角色卡上的标签（发音人）跟配置列表脱钩后，列表里只剩一行「⚠ 女青年23」，
 * 要等下一次朗读规则自己跑 `assignVoice` 才自愈——「朗读后」到「朗读前」这段时间
 * 用户看到的是失效态，且不会念书时永远不恢复。
 *
 * 用户原话：
 *  - 「标签失效其实就是分配的标签绑定的发音人没了，也就是分配失效了」；
 *  - 「如果换的分组有这个标签，那还用这个标签，不要换」。
 *
 * 所以判据**只有一个**：角色卡的 `voice` 在当前启用配置集的标签集合里找不到 → 失效 → 当场重分。
 * 换分组、批量启停、单条启停、切标签、删配置项……全部收敛到这一条，不再逐场景打补丁。
 * 标签还在（哪怕换了分组/换了配置项/换了插件）→ 不动。
 *
 * ## 挂载点（为什么不用 notifyUpdateConfig）
 * 配置列表的写入口有 100+ 处，其中不少**根本没调** `notifyUpdateConfig`
 *（子分组改名/移动、删除分组、配置项删除确认弹窗、快速编辑等），
 * 也有不少调了但只在「启用」时才调。逐处补调用必然漏。
 * 改为监听 Room 对 `system_tts_v2` / `speech_rules` 两张表的失效通知：
 * 只要表被写过（增/删/改/事务提交，不论走哪条路径），Room 就会回调 [dbObserver]，
 * 于是**新增写入口自动纳入**，零侵入。
 *
 * ## 代价
 * 启用标签集签名（排序后 hash）与上次相同 → 直接返回，不读角色表，不 eval 规则。
 * 只有签名真变了（这才是可能产生失效的时机）才扫一遍角色表。
 * 启动后首次调用签名恒为 null，会扫一次——顺带把上次会话遗留的失效卡修掉，属预期行为。
 *
 * ## 防抖
 * 触发后先等 [DEBOUNCE_MS] 再读库：
 *  - 一次「整组启用」会连发多次表失效，合并成一轮；
 *  - 删除配置项入口自己会在同一个 withIO 里立刻做显式重分配（带它自己的 toast），
 *    这里等过防抖后看到的已是修好的表，不会重复提示、也不抢它的话。
 *
 * ## 为什么不在主线程做
 * 读角色表 + 四写落盘是文件 IO。统一丢到 IO 线程的常驻消费协程里，
 * 并用 conflated Channel 合并密集触发。
 */
@OptIn(DelicateCoroutinesApi::class)
object InvalidVoiceReassigner {
    private val logger = KotlinLogging.logger("InvalidVoiceReassign")

    private const val DEBOUNCE_MS = 300L

    /** 合并触发：同一时刻最多排队一轮，密集通知自动折叠 */
    private val trigger = Channel<Unit>(Channel.CONFLATED)

    private val workerStarted = AtomicBoolean(false)

    /** 上一轮扫过的启用标签集签名；null = 本进程还没扫过（首扫） */
    @Volatile
    private var lastSignature: Int? = null

    /**
     * 重分配版本号：每实际改动一次角色表 +1。
     * 角色列表页收集它来立即重读文件（否则要等下次进页/切 Tab 才看到新标签）。
     */
    val version = MutableStateFlow(0)

    /** 监听配置表/规则表的 Room 失效通知（任意写入口都会触发） */
    private val dbObserver = object : InvalidationTracker.Observer("system_tts_v2", "speech_rules") {
        override fun onInvalidated(tables: Set<String>) {
            // 12-19 补诊断：此前监听是否真收到表变更在日志里不可见
            // （只有「真改了卡」才打日志），排查「重启才生效」时无从判断哪一环断了。
            logger.debug { "表失效通知: $tables → 排队重扫" }
            InvalidVoiceReassigner.onConfigChanged()
        }
    }

    /** 序列化「确定性调用」与「监听触发」两条路径，避免同一时刻两边各扫一遍 */
    private val scanLock = Any()

    /** 在 App.onCreate 调用一次；可重复调用（幂等） */
    fun start() {
        if (!workerStarted.compareAndSet(false, true)) return
        GlobalScope.launch(Dispatchers.IO) {
            runCatching {
                // 先把当前启用规则 id 同步给 SpeechRuleIds（与 App 启动逻辑同口径），
                // 再挂监听——保证首轮检查用的目录是对的
                val ruleId = dbm.speechRuleDao.allEnabled.firstOrNull()?.ruleId
                SpeechRuleIds.refresh(ruleId)
                dbm.invalidationTracker.addObserver(dbObserver)
                logger.info { "失效标签重分配：Room 表失效监听已注册（rule=$ruleId）" }
            }.onFailure {
                logger.warn(it) { "失效标签重分配：监听注册失败（不影响配置写入）" }
            }
            // 启动补查一次：上次会话遗留的失效卡也修掉
            trigger.trySend(Unit)
            for (ignored in trigger) {
                // 防抖：合并连续表变更，也让显式删除入口先跑完它自己的重分配
                runCatching { delay(DEBOUNCE_MS) }
                runCatching { runOnce() }.onFailure {
                    // 失败不放签名：下一轮通知还会再试。这里绝不能抛——它挂在配置写入的主链上。
                    logger.warn(it) { "失效标签重分配失败（不影响配置写入）" }
                }
            }
        }
    }

    /**
     * 配置变更后调用（由 [dbObserver] 转调，或手动触发）。
     * 立即返回，真正的工作在 IO 常驻协程里。
     */
    fun onConfigChanged() {
        trigger.trySend(Unit)
    }

    /**
     * 12-21：显式重分入口（如自动删除空音频配置项）已经改完角色表、但要走的是
     * [CharacterRecordsFile.reassignVoicesForTag] 而不是 [runOnce]，所以需要手动通知
     * 角色列表页重读文件，否则界面仍显示旧标签。
     */
    fun markRoleDataChanged() {
        version.value = version.value + 1
    }

    /**
     * 切书后调用：换书换的是另一份角色表（可能留着上次会话的失效卡），
     * 而启用标签集本身没变 → 签名比对会误判「没变化」而跳过。
     * 这里清掉签名强制重扫一遍当前书。
     */
    fun onBookSwitched() {
        lastSignature = null
        trigger.trySend(Unit)
    }

    /**
     * 确定性重分（12-19 用户令「以后标签失效立马就重新分配」）。
     *
     * ## 为什么光有 Room 监听不够
     * 监听是**异步 + 300ms 防抖 + 签名去重**三件事叠起来的：任一环没走通（设备休眠时
     * 回调迟到、App 刚启动还没注册、写库路径不触发失效通知），用户就会在角色列表看到
     * ⚠、朗读时听到兜底声——12-19 用户实报的正是这个：听了一路兜底，点开列表几个失效
     * 发音人明晃晃挂着，重启才好。监听只能是「省一次扫」的优化，不能是唯一触发点。
     *
     * 所以在两个「确定会发生」的时点直接调本函数：
     *  - 打开角色列表前（保证看到的那一刻就不带 ⚠）；
     *  - 每笔合成前的 [TextProcessor.init]（保证朗读用的一定是修好的表，
     *    且规则随后 `reloadCharacterRecords()` 读到的就是修好的表）。
     *
     * @param enabledTags 当前启用配置项的标签全集（口径与角色列表 ⚠ 判据同源）
     * @param force 跳过「启用标签集签名」去重，无条件扫一遍角色表。确定性调用一律 true：
     *   签名只认「启用标签集合变没变」，而失效卡也可能在集合没变时冒出来——朗读链自己换书
     *   （规则 JS 内部切槽并整表写回主表）走的就是这条，App 侧签名毫不知情。只读一次十几 KB
     *   的 JSON、无改动不落盘，代价远低于「用户看到 ⚠ / 听到兜底声」。
     * @return 实际改动张数（0 = 无事可做 / 落盘失败）
     */
    fun reassignNow(
        enabledTags: Collection<String>,
        notify: Boolean = true,
        ruleId: String = SpeechRuleIds.RULE_ID,
        force: Boolean = false,
    ): Int {
        val tags = enabledTags.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (tags.isEmpty()) return 0
        return synchronized(scanLock) {
            val sig = signatureOf(ruleId, tags)
            if (!force && sig == lastSignature) return@synchronized 0
            val changed = CharacterRecordsFile.reassignInvalidVoices(ruleId, tags)
            if (changed == null) {
                // 落盘失败：不记签名，下一笔再试
                logger.warn { "失效标签重分配落盘失败，等待下一轮重试（rule=$ruleId）" }
                return@synchronized 0
            }
            lastSignature = sig
            if (changed > 0) {
                logger.info {
                    "失效标签即时重分配: $changed 张卡（rule=$ruleId, 启用标签 ${tags.size} 个，确定性调用）"
                }
                version.value++
                if (notify) notifyUser(changed)
            } else {
                logger.debug { "失效标签检查: 无需改动（rule=$ruleId, 启用标签 ${tags.size} 个）" }
            }
            changed
        }
    }

    private fun runOnce() {
        val ruleId = SpeechRuleIds.RULE_ID
        // 口径与角色列表的 ⚠ 判据、朗读链 TtsRepository.getAllTts() 完全一致：
        // **全部启用项**（含备用），不看 target/tagName。能建出启用配置即证明该发音人可用。
        val enabledTags = dbm.systemTtsV2.allEnabled.mapNotNull { item ->
            (item.config as? TtsConfigurationDTO)?.speechRule?.tag?.trim()?.takeIf { it.isNotEmpty() }
        }.toSet()
        if (enabledTags.isEmpty()) {
            // 全部配置被停用：没有任何可用发音人，扫表必然白跑（也不该把卡改成别的类别）
            lastSignature = signatureOf(ruleId, enabledTags)
            return
        }
        // 与确定性调用同一条实现：签名在成功扫完之后才落，中途抛异常（文件被占等）下一轮还能重试
        reassignNow(enabledTags)
    }

    /** 签名 = 规则 id + 启用标签全集（排序去序，只关心「集合变没变」） */
    private fun signatureOf(ruleId: String, tags: Set<String>): Int =
        31 * ruleId.hashCode() + tags.sorted().hashCode()

    /**
     * 改了就得让用户知道（否则「谁动了我的发音人」无从追查）。
     * 用 App 级 Context 弹，不依赖当前页面存活；弹不出来也不影响主流程。
     */
    private fun notifyUser(count: Int) {
        runCatching {
            val ctx: Context = app
            val msg = ctx.getString(R.string.role_voice_invalid_reassigned, count)
            GlobalScope.launch(Dispatchers.Main) {
                runCatching { MultiLineToast.show(ctx, msg) }
            }
        }
    }
}
