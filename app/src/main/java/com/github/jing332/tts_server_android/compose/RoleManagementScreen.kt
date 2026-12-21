package com.github.jing332.tts_server_android.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Key
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drake.net.utils.withIO
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.GroupWithSystemTts
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.nav.NavTopAppBar
import com.github.jing332.tts_server_android.compose.systts.list.expandSpeechRuleTagsIfNeeded
import com.github.jing332.tts_server_android.compose.systts.role.BackupCenterDialog
import com.github.jing332.tts_server_android.compose.systts.role.KeyManagerActivity
import com.github.jing332.tts_server_android.compose.systts.role.RoleListScreen
import com.github.jing332.tts_server_android.conf.SpeechRuleConfig
import com.github.jing332.tts_server_android.model.rhino.speech_rule.SpeechRuleEngine
import com.github.jing332.tts_server_android.service.systts.SystemTtsService
import com.github.jing332.tts_server_android.service.systts.help.KeyListFile
import com.github.jing332.tts_server_android.service.systts.help.SystemTtsGroupsCache
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map

/** 朗读规则 id（角色数据/标签池所属规则，与插件约定一致） */
private const val ROLE_RULE_ID = "mingwuyan"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoleManagementScreen(sharedVM: SharedViewModel, pagerState: PagerState) {
    // 仅在当前页时收集 Flow，避免后台页数据变化触发重组导致滑动卡顿
    val isPageVisible = remember { derivedStateOf { pagerState.currentPage == PagerDestination.Tool.index } }
    // 12-21 进入本页加载慢修（用户实报「角色管理界面的加载也很慢，是从零到有的加载」）：
    // 原来这里在**组合期同步**跑 `dbm.systemTtsV2.getAllGroupWithTts()` 当初始值。
    // 该查询是 @Transaction 的 `SELECT * FROM SystemTtsGroup` + 全部配置项，
    // 每条配置的 `config` 列都要走 TypeConverter 做一次 kotlinx 反序列化——
    // 本机现状是 1800+ 条启用配置，等于让**主线程**在首帧前把整张表反序列化一遍。
    // 更糟的是 HorizontalPager 的 beyondViewportPageCount=1 会**提前组合相邻页**，
    // 用户在别的页签滑动时也会吃到这笔开销。
    //
    // 现在初始值取 SystemTtsGroupsCache（进程内快照）：第一次进进程时是 null（= 还没读到），
    // 由 Room 的 Flow 第一次发射来提供数据（Flow 查询本来就在 Room 的查询线程上跑）；
    // 之后每次进本页直接拿上一次的快照当初始值，不闪转圈。
    // `groupsLoaded` 就是「数据到位了没有」的判据，用来挡住
    //「首帧空列表 ⇒ 启用签名错判 ⇒ 白跑一遍 641KB 规则 eval」这个坑
    //（原注释担心的正是这件事，只是原来靠同步预取规避，现在靠 null 语义规避）。
    // 记住映射后的 Flow 实例：collectAsStateWithLifecycle 以 Flow 为 key 重启收集，
    // 每次重组都新建一个 Flow 会让订阅被反复取消重订。
    val nullableFlow = remember {
        dbm.systemTtsV2.flowAllGroupWithTts()
            .conflate()
            .map<List<GroupWithSystemTts>, List<GroupWithSystemTts>?> { it }
    }
    val groupsOrNull by nullableFlow.collectAsStateWithLifecycle(
        initialValue = SystemTtsGroupsCache.groups
    )
    // 兜底（12-21 复核提出，已确认）：原先的解遮罩唯一靠 Flow 第一次发射，
    // 一旦 Flow 因为任何原因不发射（数据库被占用、表异常、后台恢复导入），页面就永远转圈，
    // 而且 remember 状态不会自愈，只能杀进程。这里给一个超时兜底：迟迟没有数据就直接
    // 在 IO 线程查一次。
    //
    // ⚠️ 查不到数据时**绝不**伪造一份空表往下走：空表会让「启用签名」与 lastSig 不等，
    // 进而把空规则集喂给 handleText 重生成角色文件——那正是 12-13 查过的
    //「角色表清空 ⇒ 音色全重分」事故。走 groupsLoadFailed：只放行列表（列表自己的
    // 加载链对空标签集有闸，reassignNow 在 tags 为空时直接返回 0），不跑规则重生成。
    var groupsFallback by remember { mutableStateOf<List<GroupWithSystemTts>?>(null) }
    var groupsLoadFailed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (groupsOrNull != null) return@LaunchedEffect
        kotlinx.coroutines.delay(2500)
        if (groupsOrNull != null || groupsFallback != null) return@LaunchedEffect
        val direct = withIO { runCatching { dbm.systemTtsV2.getAllGroupWithTts() }.getOrNull() }
        if (direct.isNullOrEmpty()) groupsLoadFailed = true else groupsFallback = direct
    }
    val resolvedGroups = groupsOrNull ?: groupsFallback
    val groupsLoaded = resolvedGroups != null
    var cachedGroups by remember { mutableStateOf(groupsOrNull.orEmpty()) }
    val groups = resolvedGroups ?: cachedGroups
    // 每次 Flow 发射（含首帧）都刷新进程内快照：下一次进本页 / 下一次规则重生成可直接用，
    // 不必再等一次异步全表查询，更不必在主线程同步查。
    LaunchedEffect(groups) { if (groups.isNotEmpty()) SystemTtsGroupsCache.put(groups) }
    // 页面不可见时冻结 groups，避免后台重组。
    // ⚠️ 12-21：冻结只在缓存**已经有数据**时成立——cachedGroups 现在是从空列表起步的
    // （不再同步预取），若首帧恰好在别的页签（HorizontalPager 会提前组合相邻页），
    // 拿空缓存当 effectiveGroups 会把「启用签名」算成空表签名，进而白跑一遍重生成、
    // 甚至把空规则集喂给 handleText。缓存空时一律回落到 Flow 的真实数据。
    val effectiveGroups = if (isPageVisible.value) groups
    else cachedGroups.ifEmpty { groups }
    // 页面可见时更新缓存
    LaunchedEffect(groups, isPageVisible.value) {
        if (isPageVisible.value) cachedGroups = groups
    }

    val context = LocalContext.current

    // 历史遗留的「仅界面模式」宿主配置项由 cleanupRoleHostConfigItems() 启动/恢复备份后清理。

    // 自动刷新：启用配置项签名变化（增删/改名/改标签/换分组）时，
    // 后台自动运行朗读规则重新生成角色文件，确保打开角色列表时与前台配置一致。
    val enabledSig = remember(effectiveGroups) {
        effectiveGroups.flatMap { it.list }
            .filter { it.isEnabled }
            .map { it.id to (it.config as? TtsConfigurationDTO)?.speechRule?.tagName to it.order }
            .hashCode()
    }
    // lastSig 持久化到 SharedPreferences：签名与上次一致时跳过耗时的
    // JS eval + handleText，直接复用磁盘已生成的角色文件，避免每次进入都卡在加载遮罩。
    var lastSig by remember { mutableStateOf(SpeechRuleConfig.lastRoleSig.value) }
    // 签名匹配则跳过重生成、直接复用磁盘已生成的角色文件；不匹配才需要重新生成。
    //
    // 12-21：就绪判据改为「配置表读到了 AND 该跑的重生成跑完了」。
    // 原来初值是 `lastSig == enabledSig`——而 enabledSig 在 groups 还是空表时算出的是
    // 空列表的 hashCode，与持久化的 lastSig 恒不相等，于是**首帧必然进入重生成分支**，
    // 用户看到的就是「从零到有」的转圈：641KB 规则 JS eval + 全量 handleText（1800+ 条规则）+
    // 文件四写，全在这段遮罩里。等 Room Flow 把真实数据送来，签名才算准。
    // 所以没有「读到表」之前不能判就绪、更不能判「不匹配要重生成」。
    //
    // 初值仍是「签名一致即就绪」——但只在**已经读到配置表**时成立：
    // 第二次起进本页时 SystemTtsGroupsCache 里已有上一轮 Flow 的快照，
    // groupsLoaded 当场为 true 且签名一致 ⇒ 直接渲染列表，不再闪一帧转圈。
    var roleFilesReady by remember { mutableStateOf(groupsLoaded && lastSig == enabledSig) }
    // 列表重读钥匙：ON_RESUME / 后台重生成完成后自增，通知 RoleListScreen 重读文件（不卸载重建）
    var reloadKey by remember { mutableIntStateOf(0) }
    // groupsLoadFailed 也必须在 key 里：它是兜底查库失败后异步置真的，
    // 不参与 key 时这个 effect 不会重跑，下面「失败就放行列表」的分支就是死代码，
    // 页面照样无限转圈（12-21 复核指出，已确认）。
    LaunchedEffect(enabledSig, groupsLoaded, groupsLoadFailed) {
        // 数据没到位（Flow 还没首次发射）时什么都不做：
        // 此时的 enabledSig 是空表签名，拿它比对只会白跑一轮重生成。
        // 兜底也失败时：只放行列表，绝不用空表去跑规则（见 groupsLoadFailed 处注）。
        if (!groupsLoaded) {
            if (groupsLoadFailed) roleFilesReady = true
            return@LaunchedEffect
        }
        if (lastSig != enabledSig) {
            lastSig = enabledSig
            SpeechRuleConfig.lastRoleSig.value = enabledSig
            // 10-04 修（用户反馈「删除配置项后换声面板消失」）：首次就绪后，后台重生成期间
            // **不再把 roleFilesReady 置 false**——那会让外层 if 整树卸载 RoleListScreen，
            // 连开着的换声面板/暂存选择一起没（表现为「删一个配置项，面板就被关掉」）。
            // 改为列表保持挂载，重生成完 reloadKey++ 让它重读文件（被删项随之消失，其余不动）。
            // 首次进入（尚未就绪）仍需遮罩，维持原行为。
            withIO {
                runCatching {
                    val rule = dbm.speechRuleDao.getByRuleIdAll(
                        com.github.jing332.database.entities.systts.SpeechRuleIds.RULE_ID
                    )
                    if (rule != null) {
                        val engine = SpeechRuleEngine(context, rule)
                        engine.eval()
                        // 口径必须与朗读链 TtsRepository.getAllTts() 完全一致：**全部启用项**
                        // （不限 target、含备用）。曾用 getEnabledListForSort(TAG)——即"仅自定义标签
                        // 且非备用"——规则会把 fayinren.json 整份覆写成该子集，发音人池当场塌房，
                        // 表现为「停止朗读/进本页后候选只剩几条」。顺序同样照朗读链：分组 order → 组内 order。
                        // 12-21：直接用 effectiveGroups（就是本页监听的那份 Room Flow 快照），
                        // 不再单发一次 getAllGroupWithTts()——1800+ 条 config 的反序列化省一遍。
                        // 口径不变：分组 order → 组内 order，只要启用项。
                        val rules = effectiveGroups
                            .flatMap { it.list.sortedBy { t -> t.order } }
                            .filter { it.isEnabled }
                            .mapNotNull { systts ->
                                val cfg = systts.config as? TtsConfigurationDTO
                                    ?: return@mapNotNull null
                                // 12-21 复核修复：原来是 cfg.speechRule.apply{...} 就地写。
                                // config 可能来自解码缓存、被多行共享（同一份 JSON 会拿到同一个实例），
                                // 就地写会把 A 行的 id/发音人盖到 B 行上。copy() 出新实例再填。
                                cfg.speechRule.copy(
                                    configId = systts.id,
                                    voice = cfg.source.voice,
                                    displayName = systts.displayName,
                                )
                            }
                        // 标签扩容：扫描所有配置项（不限启用），补齐超出基础数量的标签
                        expandSpeechRuleTagsIfNeeded(rule, effectiveGroups.flatMap { it.list })
                        engine.handleText(SpeechRuleConfig.textParam.value, rules, poolOnly = true)
                    }
                }
            }
            roleFilesReady = true
            reloadKey++
        } else {
            // 签名匹配 ⇒ 磁盘上的角色文件就是最新的，**不需要**重跑规则。
            // 先放行列表，再去做标签扩容这件维护活：
            //
            // 12-21 加载慢修——原来「先扩容、后放行」：expandSpeechRuleTagsIfNeeded 要扫
            // 全部配置项（1800+）建类别最大序号表、可能还要写库，跑完才置 roleFilesReady，
            // 于是列表在**每次**进入本页都要等这一圈（它跟能否渲染列表毫无关系）。
            // 现在改成先渲染、后维护：状态先写、列表立即重组上屏，扩容在同一个协程里继续跑。
            roleFilesReady = true
            // 签名匹配时仍检查标签扩容：用户可能只是切换到已有大量标签的分组，
            // 签名没变但朗读规则 tags 可能还没扩容到足够数量
            withIO {
                runCatching {
                    val rule = dbm.speechRuleDao.getByRuleIdAll(
                        com.github.jing332.database.entities.systts.SpeechRuleIds.RULE_ID
                    )
                    if (rule != null) {
                        expandSpeechRuleTagsIfNeeded(rule, effectiveGroups.flatMap { it.list })
                    }
                }
            }
        }
    }

    // 运行朗读规则后回到本页（ON_RESUME）时 reloadKey++ 重建内置列表，刷新角色标签
    // 跳过首次 ON_RESUME（首次进入由 LaunchedEffect 初始加载，避免重复 load）
    // （reloadKey 声明已上移到自动重生成之前：重生成完成后也会自增它）
    var firstResume by remember { mutableStateOf(true) }
    // 11-19：自愈+备份专用钥匙——只在进 App（ON_RESUME）时自增。切 Tab 重读
    // （reloadKey）不再连带跑这两件重活，见 RoleListScreen resumeKey 注。
    var resumeKey by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (firstResume) {
                    firstResume = false
                } else {
                    reloadKey++
                    resumeKey++
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 11-18 用户实报「主办方负责人/季屿彻是空的，不是没有实时分配」：朗读中规则
    // 一直在实时建卡/分配音色并落盘，但同 Activity 内**切 Tab** 回本页不触发
    // ON_RESUME，旧快照一直挂着——磁盘 22:23 已 10 人全有音色，页面 21:56 仍空白。
    // 11-19 改「离开时预读」（用户令「点进去就是最新的」）：页签**变为不可见**即
    // reloadKey++——切走的那一刻就提前重读数据文件，回来时首帧即最新，零等待。
    // （首帧不清空旧数据，重读结果到达后原地刷新。）第一版曾在「变为可见」时
    // reloadKey++，但那样读取与首帧渲染同刻竞争 IO，列表加载出现可感知等待
    // （用户实报「点进去之后列表要等一会才出来」）——预读把它挪到用户看别的页时跑。
    // 跳过首轮：首帧由 LaunchedEffect(enabledSig) 初始加载兜住，无可预读。
    var firstTabShow by remember { mutableStateOf(true) }
    LaunchedEffect(isPageVisible.value) {
        if (!isPageVisible.value) {
            if (firstTabShow) firstTabShow = false else reloadKey++
        }
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    // 密钥管理=独立全屏页面（09-14 由弹窗改页，不再需要开关状态）；备份恢复仍是弹窗
    var showBackupCenter by remember { mutableStateOf(false) }
    var backupVersion by remember { mutableIntStateOf(0) } // 恢复/导入等大动作后强制内置列表重读
    // 顶栏「密钥」后的启用池计数（10-10 用户令·甲案）：与密钥页「启用池(N)」同源口径——
    // 读 miyue 链当前池值条数，不是密钥总条数。ON_RESUME 后 reloadKey++ 一并刷新
    //（密钥页里增删/移出池后返回本页即同步）。
    var poolCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloadKey) {
        poolCount = withIO { KeyListFile.readPool(ROLE_RULE_ID).size }
    }
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            NavTopAppBar(
                title = { Text(stringResource(R.string.role_management)) },
                actions = {
                    // 密钥 / 备份（三次定稿：emoji → 单色图标 + 文字。Key=现代钥匙、
                    // Backup=云+上箭头，均为 Material 官方语义字形，比旧 VpnKey/Save 贴切；
                    // 文字保留，避免图标并排时语义靠猜。紧凑动作，热区 ≥48dp 高；
                    // 原页内 48dp 按钮行已退役）
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clickable { KeyManagerActivity.start(context, ROLE_RULE_ID) }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Key,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(R.string.role_entry_key),
                                style = MaterialTheme.typography.labelLarge
                            )
                            // 启用池计数徽章（10-13 用户令·三处密钥入口统一为图一形式）：
                            // 池里有钥=「启用 N」（数值 = 密钥页「启用池(N)」同源，miyue 池值条数；
                            // 必带「启用」二字，10-10 用户反馈：光一个数字会读成「密钥共 N 个」）；
                            // 池空=红字「未启用」（用户令「假如说没有启用的话，要用红字写一下，未启用」
                            // ——原口径「池空不显示」作废）。构件=KeyPoolBadge（三处共用）。
                            Spacer(Modifier.width(4.dp))
                            KeyPoolBadge(poolCount)
                        }
                    }
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clickable { showBackupCenter = true }
                            // end 8（10-06 用户：「备份」离右边太近）——外层顶栏行 end 8 +
                            // 本键 end 8 = 文字右缘距屏 16，落全站内容线；start 8 保留与
                            // 密钥键的间距（10-05 审计的 end=0/「右缘 344 线」口径作废）
                            .padding(start = 8.dp, end = 8.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // 图标改书形（10-05 用户令：本键管的是「当前书籍/朗读数据」的导出导入，
                            // 与设置页的 App 级「备份与恢复」易混）。原用 Icons.Default.Backup
                            // （云+箭头）与设置页 SettingsBackupRestore 语义都是"备份"分不开；
                            // 换 Icons.Default.Book 一眼看出是"书"的事。名字仍「备份」两字（四字嫌长）。
                            Icon(
                                Icons.Default.Book,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(R.string.role_entry_backup),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
                // 书籍入口仍在书籍卡（▾管理）
            )
        }
    ) { paddingValues ->
        // 内置原生列表（拍板清死代码：插件宿主分支与开关常量已整删，
        // 回退走 git 历史；数据文件由朗读规则运行生成，不依赖插件安装）
        // 11-21 切栏卡顿修：撤掉 isPageVisible 渲染门控，只留 roleFilesReady 首次就绪门控。
        // 旧门控的副作用＝切走时整树卸载 RoleListScreen，切回时重建 + LaunchedEffect
        // 重跑全量文件 IO（readRecords/getAllGroupWithTts/VoiceMarksFile/当前书）——
        // 列表空白转圈等加载。11-19 注释里已写过「列表保持挂载，重生成完 reloadKey++
        // 让它重读文件（不卸载重建）」，但这个门控恰恰还在卸载它，与既定设计相抵。
        // 数据刷新本就有「切走预读（reloadKey++）+ 回来原地刷新」机制兜着（见上方
        // LaunchedEffect(isPageVisible)），门控唯一效果就是制造重建。
        // 撤掉后：列表常驻不重建，切回秒出；首次切到本栏时后台完成首次加载，其余不变。
        if (roleFilesReady) {
            RoleListScreen(
                tagRuleId = ROLE_RULE_ID,
                // 同一份配置表快照传给列表页，避免它再查一遍全表（见参数注释）
                configGroups = effectiveGroups,
                reloadKey = reloadKey,
                // 11-19：自愈+备份改挂 resumeKey（进 App / 备份恢复），与切 Tab 重读解绑
                resumeKey = resumeKey,
                bottomPadding = paddingValues.calculateBottomPadding(),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = paddingValues.calculateTopPadding()),
            )
        } else {
            Box(
                Modifier.fillMaxSize().padding(paddingValues),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }
    }

    // ===== 备份恢复弹窗（入口=顶栏图标；onRestored 走 reloadKey++ 让 RoleListScreen 重读文件）=====
    // 密钥管理已改独立页面（KeyManagerActivity），不在此渲染；恢复备份后角色列表重读
    if (showBackupCenter) {
        BackupCenterDialog(
            tagRuleId = ROLE_RULE_ID,
            version = backupVersion,
            onDismiss = { showBackupCenter = false },
            onRestored = { backupVersion++; reloadKey++; resumeKey++ },
        )
    }
}

/**
 * 清理历史"仅界面模式"角色管理宿主配置项。
 *
 * 直连改造后角色管理栏直接挂载插件 UI，宿主配置项只是历史遗留——其 source.data
 * 从不作为数据源（插件数据全在 chajian 本地文件），删除零损失。
 * App 启动与恢复备份后各调用一次；恢复旧备份可能带回宿主项，靠第二处兜底。
 */
fun cleanupRoleHostConfigItems() {
    val hosts = dbm.systemTtsV2.all.filter { item ->
        ((item.config as? TtsConfigurationDTO)?.source as? PluginTtsSource)?.isUiOnly == true
    }
    if (hosts.isEmpty()) return
    dbm.systemTtsV2.delete(*hosts.toTypedArray())
    SystemTtsService.notifyUpdateConfig()
}
