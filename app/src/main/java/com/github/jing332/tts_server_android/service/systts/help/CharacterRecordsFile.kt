package com.github.jing332.tts_server_android.service.systts.help

import android.util.Log
import io.github.oshai.kotlinlogging.KotlinLogging
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 角色管理本地文件的 app 侧读写通道（用户 09-08 互通定稿）：
 * 角色管理插件经 ttsrv.readTxtFile/writeTxtFile 把数据存在
 * /storage/emulated/0/Download/chajian/<tagRuleId>/ 下——
 *  - characterRecords.json：[{name=角色名, voice=发音人标签, gender, age...}]（绑定关系）
 *  - fayinren.json：["标签1","标签2"...]（规则声明的发音人标签池，换发音人候选）
 * 日志快捷面板「发音人调整」与其同源读写，实现与角色管理换发音人完全互通。
 *
 * 注意：JSON 键序不保证与 JS 写入一致（org.json），JS 侧按键读取不受影响；
 * 写回保持 2 空格缩进，与 ttsrv 侧 JSON.stringify(x, null, 2) 观感一致。
 */
object CharacterRecordsFile {
    private const val TAG = "CharacterRecordsFile"
    // 11-20 串书追查（03:30:40 剔 6 人查不到写方）：android.util.Log 的 Log.i 只进 logcat，
    // **不进 debug.log**（logback root 收的是 KotlinLogging 通道，实锤名单 TtsManager/BgmPlayer/JsNet…）。
    // 邮筒 gengxin.json 的每个写方必须留痕到 debug.log 才能对上「谁在切书窗口写了别书角色」——
    // 统一走这个 logger，函数名+书名+条数+文件清单一行全带。
    private val fileLogger = KotlinLogging.logger("CharacterRecords")
    private const val BASE_DIR = "/storage/emulated/0/Download/chajian"

    /**
     * 11-20 邮筒信封化（串书根治第二步，用户拍板「要改」）：
     * gengxin.json 是三方共享邮筒（App 写 / 规则消费），旧格式=裸数组、内容无书名——
     * 换书窗口期写进去的是哪本书的表，消费端只能靠语料核验猜（03:30:40 剔 6 人）。
     * 现改为**信封** {"book":"写这一刻的当前书","records":[...]}：写方盖章、消费验章，
     * 章不匹配整份丢弃并点名写方。规则侧（v1.7.52+）对信封验 book==data.json.bookName；
     * 裸数组（旧版 App/漏网写方写的）按旧口径降级处理并打日志。
     * 写入口统一走 [writeGengxinEnvelope]，书名取写这一刻的 cunfang.txt——
     * 注意必须在 cunfang.txt **已切到目标书之后**调用（switchBook 现有顺序恰好如此：
     * 先写三份再切 cunfang，故信封章取的是**旧书**——这里特意保持与旧数据流一致：
     * 邮筒装的本来就是「按旧书内存态导出的表」，规则侧验章拿它和 data.json 对比，
     * 换书窗口期两者必不一致 → 规则丢弃，正是我们要的拦截效果）。
     */
    private fun writeGengxinEnvelope(d: File, recordsJson: String) {
        val book = runCatching { readCurrentBookSync(d) }.getOrDefault("")
        val envelope = JSONObject().apply {
            put("book", book)
            put("records", JSONArray(recordsJson))
        }
        File(d, "gengxin.json").writeText(envelope.toString(2))
        fileLogger.info { "gengxin 写入(book=$book, n=${JSONArray(recordsJson).length()}) 信封盖章" }
    }

    /** 同步读当前书名（cunfang.txt；空/缺失/异常=空串）——writeGengxinEnvelope 专用 */
    private fun readCurrentBookSync(d: File): String =
        runCatching { File(d, "cunfang.txt").readText().trim() }.getOrDefault("")

    private fun recordsFile(tagRuleId: String) = File(File(BASE_DIR, tagRuleId), "characterRecords.json")

    /**
     * 换声面板「点了等于没点」的静默出口留痕（11-23，用户实报「第一次点确定还是聆小珊，
     * 后来几次都成功」——拿 18:36 场日志反推半天，只能确认 18:36:45 之前零写入，
     * 到底卡在哪一条出口查不出来）。
     *
     * 面板上有几条路径只弹一句 Toast 就 return：没选中音色（只切了分类）、
     * 所选正是当前绑定那条、rebind 返回 false（角色定位不到/规则文件缺失）、
     * 换分类时该分类无可随机候选。它们不写盘，原先也**不进 debug.log**，
     * 于是「第一次为什么没换成」在日志里完全无痕。统一从这个入口补一行：
     * 原因 + 角色 + 当前标签 + 分类/候选数。
     */
    fun traceVoiceNoop(
        reason: String,
        character: String,
        currentVoice: String,
        extra: String = "",
    ) {
        fileLogger.info {
            "换声未落库: $reason char=$character current=${currentVoice.ifBlank { "?" }}" +
                (if (extra.isBlank()) "" else " $extra")
        }
    }

    // ==================== 写后校验（11-23 竞态兜底）====================
    //
    // ## 为什么光加锁不够
    // [synchronized] 只能串行**本进程内**的读-改-写。真正的对手是朗读规则 JS
    // （`CharacterManager.prototype.saveRecords`）——它在**另一个进程**里持有一张
    // 内存角色表，只要触发（建档 / moveRecordToTop / 别名合入 / 邮筒消费后回写）
    // 就整表覆盖 `characterRecords.json`，不读我们刚写的那一份。
    //
    // 真机 11-23 01:21 那场留了痕：App 侧 rebind 与规则侧整表回写在 14 秒里交错
    // 7 次，用户「连点了几次都不成功、隔一会儿又成功」正是这个窗口——谁后写谁赢。
    //
    // ## 兜底口径：写完必须回读确认
    // 能赢的唯一办法是**发现自己没赢时再写一次**。所有改绑落盘后都走 [_verifyVoiceWritten]：
    // 回读 `characterRecords.json`，该角色的 voice 仍是旧值（= 被规则覆盖了）就重写，
    // 最多 [VOICE_WRITE_VERIFY_TRIES] 次、每次间隔 [VOICE_WRITE_VERIFY_GAP_MS]。
    // 规则侧 `saveRecords` 是整表覆盖、不是定时任务，重写几次基本都能落在它两笔之间；
    // 真到重试上限仍被覆盖，就把这行打进 debug.log——至少下次报障能对上账。
    //
    // ⚠️ 为什么不干脆改成「先读规则内存」：读不到。JS 的 characterManager 只活在
    // 脚本运行时里，App 侧唯一通道是 `gengxin.json` 这个单向邮筒（规则读完即删），
    // 而且它也是异步消费的。回读磁盘已经是 App 侧能拿到的最新事实。

    /** 写后校验重试次数（规则侧整表回写的窗口通常 <200ms，3 次足够覆盖） */
    private const val VOICE_WRITE_VERIFY_TRIES = 3

    /** 写后校验重试间隔（毫秒） */
    private const val VOICE_WRITE_VERIFY_GAP_MS = 80L

    /**
     * 回读磁盘确认 [characterName] 的 voice 已经是 [expectVoice]；不是就重写入一次。
     *
     * @param rewrite 重写入的动作（把同一份 json 再落一遍四写）
     * @return true=最终确认已是新值；false=重试上限内一直被覆盖（已留痕）
     */
    private fun verifyVoiceWritten(
        tagRuleId: String,
        characterName: String,
        expectVoice: String,
        rewrite: () -> Unit,
    ): Boolean {
        repeat(VOICE_WRITE_VERIFY_TRIES) { attempt ->
            val onDisk = runCatching { readCharacterVoice(tagRuleId, characterName) }.getOrNull()
            if (onDisk == null || onDisk == expectVoice) return true
            if (attempt < VOICE_WRITE_VERIFY_TRIES - 1) {
                // 被规则侧整表覆盖了：等一下再重写（给它那笔落盘的时间）
                runCatching { Thread.sleep(VOICE_WRITE_VERIFY_GAP_MS) }
                runCatching { rewrite() }
            } else {
                fileLogger.warn {
                    "写后校验失败: char=$characterName 期望=$expectVoice 磁盘=$onDisk " +
                        "（重试 $VOICE_WRITE_VERIFY_TRIES 次仍被规则侧整表覆盖，请重开角色页确认）"
                }
                Log.w(TAG, "verifyVoiceWritten: $characterName 期望 $expectVoice 实为 $onDisk")
                return false
            }
        }
        return true
    }
    private fun poolFile(tagRuleId: String) = File(File(BASE_DIR, tagRuleId), "fayinren.json")

    /** 发音人标签池（fayinren.json，规则运行时生成）；文件缺失/损坏返回空列表 */
    fun readVoicePool(tagRuleId: String): List<String> {
        val f = poolFile(tagRuleId)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                arr.optString(i).trim().takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "readVoicePool failed: ${e.message}")
            emptyList()
        }
    }

    /** 指定角色名当前绑定的发音人标签；未找到返回 null */
    fun readCharacterVoice(tagRuleId: String, characterName: String): String? {
        val f = recordsFile(tagRuleId)
        if (!f.exists()) return null
        return try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("name") == characterName) {
                    return o.optString("voice").trim().takeIf { it.isNotEmpty() }
                }
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "readCharacterVoice failed: ${e.message}")
            null
        }
    }

    /**
     * 占用表：voice 标签 → 占用它的角色名列表（与角色管理 v10 getVoiceAssignedCount 同源同口径，
     * 读同一份 characterRecords.json）。文件缺失/损坏返回空表。
     * 日志面板候选行据此标「已用」徽章（方案A）。
     */
    fun readVoiceOwnerMap(tagRuleId: String): Map<String, List<String>> {
        val f = recordsFile(tagRuleId)
        if (!f.exists()) return emptyMap()
        return try {
            val arr = JSONArray(f.readText())
            val map = LinkedHashMap<String, MutableList<String>>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val voice = o.optString("voice").trim()
                val name = o.optString("name").trim()
                if (voice.isEmpty() || name.isEmpty()) continue
                map.getOrPut(voice) { mutableListOf() }.add(name)
            }
            map
        } catch (e: Exception) {
            Log.w(TAG, "readVoiceOwnerMap failed: ${e.message}")
            emptyMap()
        }
    }

    /**
     * 从发音人标签池（fayinren.json）移除某标签，避免规则下次运行时重新生成该配置项
     *（与角色管理 v10 doDeleteVoiceInternal 第二步同源）。文件缺失/移除后为空也返回 true。
     */
    @Synchronized
    fun removeFromPool(tagRuleId: String, tag: String): Boolean {
        val f = poolFile(tagRuleId)
        if (!f.exists() || tag.isBlank()) return true
        return try {
            val arr = JSONArray(f.readText())
            val kept = JSONArray()
            for (i in 0 until arr.length()) {
                val v = arr.optString(i)
                if (v != tag) kept.put(v)
            }
            f.writeText(kept.toString(2))
            Log.i(TAG, "removeFromPool: $tag (remaining ${kept.length()})")
            true
        } catch (e: Exception) {
            Log.w(TAG, "removeFromPool failed: ${e.message}")
            false
        }
    }

    /**
     * 把角色 [characterName] 的绑定改到 [newVoiceTag]（同名记录全部改，含别名合并的重复项），
     * 与角色管理「更换发音人」写同一文件同一字段。成功返回 true。
     */
    /**
     * 插件音色模式改绑（11-17）：`voice` 存插件音色 id（如 Fish 的 32 位 hex），
     * `voiceName` 存显示名。换声面板在「插件音色」入口选中后走这里。
     */
    @Synchronized
    fun rebindPluginVoice(
        tagRuleId: String,
        characterName: String,
        voiceId: String,
        voiceName: String,
    ): Boolean = rebind(tagRuleId, characterName, voiceId, voiceName)

    @Synchronized
    fun rebind(
        tagRuleId: String,
        characterName: String,
        newVoiceTag: String,
        voiceDisplayName: String? = null,
    ): Boolean {
        val dir = File(BASE_DIR, tagRuleId)
        val f = recordsFile(tagRuleId)
        if (!f.exists() || characterName.isBlank() || newVoiceTag.isBlank()) return false
        return try {
            val arr = JSONArray(f.readText())
            var changed = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("name") == characterName) {
                    o.put("voice", newVoiceTag)
                    if (!voiceDisplayName.isNullOrBlank()) o.put("voiceName", voiceDisplayName)
                    arr.put(i, o)
                    changed++
                }
            }
            if (changed == 0) return false
            // 落盘走白名单，与 saveRecords 同形态
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.put(storedRecord(o))
            }
            val json = out.toString(2)
            f.writeText(json)
            // 照插件 doFixVoiceForIndex → saveCharacterData 的**四写**：characterRecords +
            // shuming.<当前书> + gengxin + characterRecords_backup 一起落。
            // ① gengxin.json：规则每次朗读开头消费它（整体替换内存角色表后删文件），角色管理换绑后
            //    必写；只写主文件时规则内存不刷新，下次 saveRecords 会用旧内存数据把改的覆盖掉。
            // ② characterRecords_backup.json：旧版没写，备份里仍是**旧发音**，框架一旦从备份回退
            //    就把刚换的发音顶回去——正是本函数 KDoc 早先警告过的隐患，这次补上。
            val book = readCurrentBook(tagRuleId)
            runCatching {
                File(dir, "shuming.$book.json").writeText(json)
                writeGengxinEnvelope(dir, json)
                File(dir, "characterRecords_backup.json").writeText(json)
            }.onSuccess {
                // 11-20：邮筒写方留痕（进 debug.log）——换声改绑也会经 gengxin 通知规则
                fileLogger.info { "rebind(book=$book, char=$characterName, n=$changed) -> shuming.$book+gengxin(信封)+backup 三写" }
            }
            Log.i(TAG, "rebind: $characterName -> $newVoiceTag ($changed records, 4 files)")
            // 11-23 竞态兜底：回读确认没被规则侧整表覆盖，被覆盖就再写一遍（见 verifyVoiceWritten）
            verifyVoiceWritten(tagRuleId, characterName, newVoiceTag) {
                runCatching {
                    f.writeText(json)
                    File(dir, "shuming.$book.json").writeText(json)
                    writeGengxinEnvelope(dir, json)
                    File(dir, "characterRecords_backup.json").writeText(json)
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "rebind failed: ${e.message}")
            false
        }
    }

    // ==================== 同类别发音人再分配（10-04 新增，用户拍板）====================
    // 用途：①删除配置项后立即给受影响角色换一个同类别发音人（不再等朗读时规则自愈）；
    // ②角色列表行末 ⋮「再次分配」手动换一个。
    // 选声语义**照搬朗读规则 assignVoice 的主路**：候选=池 ∩ 启用标签 ∩ 同类别前缀
    //（女青年01→先挑女青年NN）；先挑零占用 → 均匀随机；全占用 → 最少占用档 → 档内均匀随机；
    // 逐角色顺序分配、边分边记占用。同类别一个候选都没有时走兜底（年龄优先级依次换组 →
    // 同性别全量 → 规则兜底标签 → 任意启用标签），避免失效标签永远停在 ⚠（用户 12-21 定）。

    /** 14 类发音人类别白名单（与换声面板 voiceCategories 同表）；剥尾部序号取类别名。
     *  不在表内（括号1-4/音效/duihua 等单例类别）返回 null → UI 隐藏「再次分配」。 */
    private val VOICE_CATEGORIES = listOf(
        "女青年", "男青年", "女中年", "男中年", "女老年", "男老年",
        "少女", "少年", "女童", "男童", "女主", "男主", "特殊女", "特殊男",
    )

    /** 单例功能标签：没有「同类别序号」可替换，失效时只能跨类兜底（narration/括号1-4/对话兜底）。 */
    private val SINGLETON_RULE_TAGS = setOf(
        "narration", "duihua", "duihuaA", "duihuaB",
        "括号1", "括号2", "括号3", "括号4",
    )
    /** 本地音效槽位标签：同族 localSoundN 可以互相补位（与朗读规则 detectAvailableVoices 同口径）。 */
    private val LOCAL_SOUND_TAG = Regex("^localSound\\d+$")

    fun categoryBaseOf(tag: String): String? {
        val t = tag.trim()
        if (t.isEmpty()) return null
        val base = Regex("^(.*[\\u4e00-\\u9fa5])\\d{0,4}$").find(t)?.groupValues?.getOrNull(1) ?: return null
        return base.takeIf { it in VOICE_CATEGORIES }
    }

    /** 朗读规则 assignVoice 的年龄降级顺序（男/女各一组，组内依次尝试）。 */
    private val MALE_PRIORITY_CATEGORIES = listOf("男青年", "男中年", "少年", "男老年")
    private val FEMALE_PRIORITY_CATEGORIES = listOf("女青年", "少女", "女中年", "女童")
    /** 同性别全部分类（含年龄优先级之外的类别，特殊男/特殊女按标签名归到男/女）。 */
    private val MALE_ALL_CATEGORIES = MALE_PRIORITY_CATEGORIES + listOf("男童", "男主", "特殊男")
    private val FEMALE_ALL_CATEGORIES = FEMALE_PRIORITY_CATEGORIES + listOf("女老年", "女主", "特殊女")

    /** 标签所属性别族（用于同类删空后的兜底，不做音色精确匹配）。 */
    private fun genderOfVoiceCategory(base: String?): String? = when (base) {
        in MALE_ALL_CATEGORIES -> "男"
        in FEMALE_ALL_CATEGORIES -> "女"
        else -> null
    }

    /** 规则自己定义的标签（14 类人群词/男主女主/特殊男/女、单例功能标签、localSoundN）；
     *  插件音色 id 与 duihua 动态自定义值不在此列，遇到时跳过、不猜。 */
    private fun isKnownRuleVoiceTag(tag: String): Boolean =
        categoryBaseOf(tag) != null || tag in SINGLETON_RULE_TAGS || LOCAL_SOUND_TAG.matches(tag)

    /**
     * 同类别选一个发音人（照 1003 assignVoice 口径）。[poolEnabled] 为已筛好的候选集合
     * （11-10 起 = 启用标签全集，不再与 fayinren.json 取交集）。
     * [selfIndex] 是要改的记录下标（占用计数时排除自己）；
     * 批量调用时把 [records] 里已改的当占用即自然实现「同批尽量不同声」。无候选返回 null。
     */
    fun pickCategoryVoice(
        oldTag: String,
        records: List<RoleRecord>,
        selfIndex: Int,
        poolEnabled: Collection<String>,
    ): String? {
        val base = categoryBaseOf(oldTag) ?: return null
        val candidates = poolEnabled.filter { t ->
            t != oldTag && t.length > base.length && t.startsWith(base) &&
                t.substring(base.length).all { it.isDigit() }
        }.distinct()
        if (candidates.isEmpty()) return null
        // 占用计数：除自己外，每个 tag 被多少条记录绑定
        val usage = HashMap<String, Int>()
        records.forEachIndexed { i, r ->
            if (i == selfIndex) return@forEachIndexed
            val v = r.voice
            if (v.isNotEmpty()) usage[v] = (usage[v] ?: 0) + 1
        }
        val unused = candidates.filter { (usage[it] ?: 0) == 0 }
        if (unused.isNotEmpty()) return unused.random()
        val minUse = candidates.minOf { usage[it] ?: 0 }
        return candidates.filter { (usage[it] ?: 0) == minUse }.random()
    }

    /**
     * 同类候选全部删空时的兜底音色（用户 12-21：「失效的标签也不能一直失效」）。
     *
     * 顺序（与朗读规则 assignVoice 的退让顺序同源）：
     *      ⓪ 本地音效标签 localSoundN 先找同族其它 localSoundN；
     *      ① 按年龄优先级依次换组：男→男青年/男中年/少年/男老年；
     *         女→女青年/少女/女中年/女童；
     *      ② 同性别全部分类（再补男童/男主/特殊男 或 女老年/女主/特殊女）；
     *      ③ 规则兜底标签（男→duihuaA，女→duihuaB，其他→括号4）；
     *      ④ 单例功能标签：narration/括号1-3 优先括号4，括号4 优先 narration；
     *         再任意启用标签（避开本地音效槽后全量），避免标签永远失效。
     * 同一档内按占用次数最少优先，次数相同随机，与 [pickCategoryVoice] 同口径。
     *
     * 只在「同类已经没有任何候选」时调用；调用方只在旧标签失效时走这里，
     * 插件音色 id（不在 [isKnownRuleVoiceTag] 内）不会被当成可替换标签。
     */
    private fun pickFallbackVoice(
        oldTag: String,
        records: List<RoleRecord>,
        selfIndex: Int,
        poolEnabled: Collection<String>,
        rec: RoleRecord,
    ): String? {
        val pool = poolEnabled.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (pool.isEmpty()) return null
        val base = categoryBaseOf(oldTag)
        val isLocalSound = LOCAL_SOUND_TAG.matches(oldTag)
        val gender = when {
            isLocalSound -> null
            base != null -> genderOfVoiceCategory(base)
            oldTag == "duihuaA" -> "男"
            oldTag == "duihuaB" -> "女"
            oldTag == "duihua" -> rec.gender.takeIf { it == "男" || it == "女" }
            oldTag in SINGLETON_RULE_TAGS -> null
            else -> rec.gender.takeIf { it == "男" || it == "女" }
        }
        val ruleFallbackTag = when (gender) {
            "男" -> "duihuaA"
            "女" -> "duihuaB"
            else -> "括号4"
        }
        val groups = ArrayList<List<String>>()
        if (isLocalSound) {
            // 本地音效失效先找同族其它槽位（localSound2/3…），避免把音效角色塞成普通说话人。
            groups.add(pool.filter { it != oldTag && LOCAL_SOUND_TAG.matches(it) })
        }
        if (gender != null) {
            val priority = if (gender == "男") MALE_PRIORITY_CATEGORIES else FEMALE_PRIORITY_CATEGORIES
            val all = if (gender == "男") MALE_ALL_CATEGORIES else FEMALE_ALL_CATEGORIES
            val ordered = (priority + all).distinct()
            for (cat in ordered) {
                groups.add(pool.filter { it != oldTag && categoryBaseOf(it) == cat })
            }
            if (ruleFallbackTag in pool) groups.add(listOf(ruleFallbackTag))
        }
        // 单例功能标签（旁白/括号/流式音效）：优先找中性旁白类，再找其它单例功能标签。
        val specialFallbackOrder = when (oldTag) {
            "括号4" -> listOf("narration", "括号1", "括号3", "括号2")
            "narration", "括号1", "括号2", "括号3" -> listOf("括号4", "narration", "括号1", "括号3", "括号2")
            else -> listOf("括号4")
        }
        for (tag in specialFallbackOrder) {
            if (tag != oldTag && tag in pool) groups.add(listOf(tag))
        }
        // 任意启用标签兜底时，先避开本地音效槽（能出声的普通发音人更合适），最后才全量。
        groups.add(pool.filter { !LOCAL_SOUND_TAG.matches(it) })
        groups.add(pool)

        val usage = HashMap<String, Int>()
        records.forEachIndexed { i, r ->
            if (i == selfIndex) return@forEachIndexed
            val v = r.voice
            if (v.isNotEmpty()) usage[v] = (usage[v] ?: 0) + 1
        }
        for (group in groups) {
            val candidates = group.filter { it != oldTag }
            if (candidates.isEmpty()) continue
            val minUse = candidates.minOf { usage[it] ?: 0 }
            val best = candidates.filter { (usage[it] ?: 0) == minUse }
            return best.random()
        }
        return null
    }

    /** 先同类，后兜底；[allowFallback] 仅用于失效标签（正常标签的手动随机不跨类）。 */
    private fun pickReplacementVoice(
        oldTag: String,
        records: List<RoleRecord>,
        selfIndex: Int,
        poolEnabled: Collection<String>,
        rec: RoleRecord,
        allowFallback: Boolean,
    ): String? {
        pickCategoryVoice(oldTag, records, selfIndex, poolEnabled)?.let { return it }
        return if (allowFallback) pickFallbackVoice(oldTag, records, selfIndex, poolEnabled, rec) else null
    }

    /**
     * 删除配置项联动：把当前书所有绑定 [oldTag] 的角色逐个改绑同类别新发音人
     *（同批边分边记、尽量不同声）；同类别整类删空时走兜底音色（不把角色永远留在失效态）。
     * 有改动才四写落盘。返回改动的记录数。
     */
    @Synchronized
    fun reassignVoicesForTag(tagRuleId: String, oldTag: String, enabledTags: Collection<String>): Int {
        val records = readRecords(tagRuleId)
        if (records.isEmpty()) return 0
        // 28 改（用户令 11-10）：候选池只认启用配置，不再与 fayinren.json 取交集。
        // 理由同换声面板（见 VoicePickerDialog 同段注释）：池文件由规则脚本运行时生成，
        // 受「规则版本未同步 / saveVoicesToFile 关闭 / duihua 解析失败」影响，会漏掉
        // 已启用且实际可用的标签——取交集会让这些标签在改绑时被跳过。
        // 能建出启用配置即证明该发音人可用，故直接用启用标签全集。
        val poolEnabled = enabledTags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        var changed = 0
        for (i in records.indices) {
            val rec = records[i]
            if (rec.voice != oldTag) continue
            // 删除配置项后的立即重分配：同类有候选先用同类；整类删空时走兜底，
            // 不再把角色永远留在 ⚠ 状态（后续 InvalidVoiceReassigner 扫描也会兜住）。
            val newVoice = pickReplacementVoice(oldTag, records, i, poolEnabled, rec, true) ?: continue
            rec.obj.put("voice", newVoice)
            changed++
        }
        if (changed > 0) saveRecords(tagRuleId, records)
        return changed
    }

    /**
     * 失效标签批量修复（12-17 用户令）：「分配失效」的唯一判据是——角色卡上的标签
     * 在当前**启用配置集**里已经找不到任何一条（这正是角色列表显示「标签 + ⚠」的条件）。
     * 只要还找得到，哪怕它换了分组、换成了另一条配置项、换了来源插件，都**一律不动**
     *（用户原话：「如果换的分组有这个标签，那还用这个标签，不要换」）。
     *
     * 与 [reassignVoicesForTag] 的分工：那个只管「某一个标签被删空」，由删除入口显式调用；
     * 这个不关心是什么动作导致的，只按最终启用集对全表扫一遍——换分组/批量启停/单条启停/
     * 切标签/删配置项，全部收敛到这一条判据，不再逐场景打补丁。
     *
     * 逐条口径：
     * - `voice` 为空 → 跳过（规则侧建卡/兜底分配本来就会处理，这里插手反而抢跑）；
     * - `voice` 仍在启用集 → 跳过（用户令：有这个标签就继续用）；
     * - 插件音色 id 等非规则标签 → 跳过（见 [isKnownRuleVoiceTag]）；
     * - 14 类人群词/单例功能标签失效 → 先同类别候选；同类删空则按「年龄优先级依次换组 →
     *   同性别全量 → 规则兜底标签（duihuaA/B、括号4）→ 任意启用标签」兜底
     *   （用户 12-21：失效标签不能一直失效）。
     *
     * 落盘只走一次 [saveRecords]（与 [reassignVoicesForTag] 同口径）。规则的整表回写竞态
     * 由 gengxin 邮筒信封化 + 下次开口时的规则自愈覆盖，这里不逐条做 [verifyVoiceWritten]。
     *
     * @param enabledTags 当前**启用**配置项的标签全集（含备用项，与角色列表 ⚠ 判据同源）
     * @return 实际改动的记录数（0 = 无事可做）；null = 有改动但落盘失败（调用方别记签名，下轮重试）
     */
    @Synchronized
    fun reassignInvalidVoices(tagRuleId: String, enabledTags: Collection<String>): Int? {
        val records = readRecords(tagRuleId)
        if (records.isEmpty()) return 0
        val valid = enabledTags.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        // 一条启用项都没有 = 全部配置被停用：此时任何候选都不存在，扫表只会白读盘
        if (valid.isEmpty()) return 0
        val pool = valid.toList()
        var changed = 0
        // 12-19：分档计数。此前只在「真有改动」时打日志 ⇒「机制没触发」与「触发了但判不该改」
        // 在日志里完全一样，只能靠重启后是否恢复倒推（12-19 排查就卡在这里）。
        var invalidSeen = 0
        var noCategory = 0
        var noCandidate = 0
        var fallback = 0
        for (i in records.indices) {
            val rec = records[i]
            val current = rec.voice
            if (current.isEmpty()) continue
            if (current in valid) continue
            invalidSeen++
            // 插件音色 id 等非规则标签不归这里处理（它们本来就不在启用标签集里）；
            // 14 类人群词、单例功能标签、本地音效标签失效都走「同类 → 性别/同族兜底 → 任意启用」。
            if (!isKnownRuleVoiceTag(current)) {
                noCategory++
                continue
            }
            // 整类删空 / 同类只剩自己：不能再保持 ⚠ 永远失效（用户 12-21）。
            // 先保持原分类；无同类候选时按朗读规则降组顺序（年龄优先级→同性别全量→兜底标签）兜底。
            val sameCategory = pickCategoryVoice(current, records, i, pool)
            val newVoice = sameCategory ?: pickFallbackVoice(current, records, i, pool, rec)
            if (newVoice == null) {
                noCandidate++
                continue
            }
            if (sameCategory == null) fallback++
            rec.obj.put("voice", newVoice)
            changed++
        }
        fileLogger.debug {
            "失效标签扫描: 角色 ${records.size} 条，失效 $invalidSeen 条，重分 $changed 条，" +
                "其中跨类兜底 $fallback 条，类别认不出 $noCategory 条，无候选 $noCandidate 条（启用标签 ${valid.size} 个）"
        }
        if (changed > 0) {
            val ok = saveRecords(tagRuleId, records)
            fileLogger.info {
                "失效标签重分配: ${changed} 张卡（启用标签 ${valid.size} 个，落盘=$ok）"
            }
            if (!ok) return null
        }
        return changed
    }

    /** 「再次分配」：给单条记录换一个同类别发音人（≠当前）；失效标签同类删空时按朗读规则
     *  的降组顺序兜底。成功四写落盘并返回新 tag；无候选 null。
     *
     * ⚠️ 11-19 用户实报「长按标签换声换错了人」后改按**角色名**定位，不再按下标：
     * 角色列表 11-19 加了「冻结显示顺序」（frozenOrder，治朗读时 moveRecordToTop 致行序跳变），
     * 显示顺序被钉死后**显示下标 ≠ 文件下标**——而规则的 moveRecordToTop 一直在改文件顺序。
     * 于是「按显示下标取文件记录」会取到**另一条**角色（改的是 B 的声音，提示却说 A）。
     * 偶发的原因：只有「朗读重排过文件 + 页面没重进（重进会按新文件顺序重建 frozenOrder，
     * 重新对齐）」这个窗口内才错；窗口外显示序=文件序，一切正常。
     *
     * @param name 角色名（显示层身份）
     * @param currentVoice 该角色当前的标签（同名多条时用于二次区分）
     */
    @Synchronized
    fun rerollVoice(tagRuleId: String, name: String, currentVoice: String, enabledTags: Collection<String>): String? {
        val records = readRecords(tagRuleId)
        val idx = locateRecord(records, name, currentVoice) ?: run {
            Log.w(TAG, "rerollVoice: 定位不到角色「$name」(voice=$currentVoice)，未改动")
            return null
        }
        val rec = records[idx]
        // 28 改（用户令 11-10）：候选池只认启用配置，不再与 fayinren.json 取交集。
        // 理由同换声面板（见 VoicePickerDialog 同段注释）：池文件由规则脚本运行时生成，
        // 受「规则版本未同步 / saveVoicesToFile 关闭 / duihua 解析失败」影响，会漏掉
        // 已启用且实际可用的标签——取交集会让这些标签在改绑时被跳过。
        // 能建出启用配置即证明该发音人可用，故直接用启用标签全集。
        val poolEnabled = enabledTags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val allowFallback = rec.voice !in poolEnabled
        val newVoice = pickReplacementVoice(rec.voice, records, idx, poolEnabled, rec, allowFallback) ?: run {
            Log.i(TAG, "rerollVoice: 「$name」(voice=$currentVoice) 无可用候选，未改动")
            return null
        }
        // 11-19：落盘前把「改的是谁」打进日志。
        // 之前只有 UI 层 toast 说改了谁，数据层改的哪条完全不可查——用户实报「换了别人的」
        // 时无法从日志判定真假（截图也没法证明）。带上 fileIndex 与改前/改后标签，
        // 下次再报就能直接对账：定位到的角色名必须 == 用户按的那行。
        Log.i(
            TAG,
            "rerollVoice: 角色=「${rec.name}」 fileIndex=$idx 标签 ${rec.voice} → $newVoice" +
                "（请求方给的 name=$name voice=$currentVoice，记录数=${records.size}）"
        )
        val oldVoice = rec.voice   // 必须先抓：put 之后 rec.voice 读到的就是新值了
        rec.obj.put("voice", newVoice)
        saveRecords(tagRuleId, records)
        // 11-23 竞态兜底（同 rebind）：回读确认没被规则侧整表覆盖
        val ok = verifyVoiceWritten(tagRuleId, rec.name, newVoice) {
            runCatching { saveRecords(tagRuleId, records) }
        }
        if (!ok) {
            // 被覆盖且重试到上限：把「长按随机」这条链也留痕到 debug.log
            //（此前只走 android.util.Log，debug.log 里查不到任何痕迹）
            fileLogger.warn { "rerollVoice 写后校验未通过: char=${rec.name} 期望=$newVoice" }
        }
        // 11-23：与 rebind 对齐——成功/落盘都留一行到 debug.log，
        // 之前这里只有 android.util.Log（只进 logcat），失败在 debug.log 里完全查不到
        fileLogger.info {
            "rerollVoice(char=${rec.name}, $oldVoice -> $newVoice, n=${records.size}, verified=$ok)"
        }
        return newVoice
    }

    /**
     * 按角色身份在记录表里定位下标。
     *
     * 11-19：显示顺序与文件顺序解耦后，下标不再可靠，故一律改按**名字**定位。
     * 定位次序：名字唯一 → 直接命中；同名多条 → 先按当前标签筛；标签也相同 → 按
     * [RoleIdentity.ordinal]（同名同标签里的第几条）取。
     *
     * @return 文件里的下标；找不到返回 null
     */
    private fun locateRecord(records: List<RoleRecord>, identity: RoleIdentity): Int? =
        locateIn(
            names = records.map { it.name },
            voices = records.map { it.voice },
            identity = identity,
        )

    private fun locateRecord(records: List<RoleRecord>, name: String, currentVoice: String = ""): Int? =
        locateRecord(records, RoleIdentity(name, currentVoice))

    /**
     * [locateRecord] 的纯逻辑内核（不碰 Android 类，可被 JVM 单元测试直接覆盖）。
     *
     * 分成两层的原因：`RoleRecord` 包的是 `org.json.JSONObject`（Android 才有），
     * 把定位逻辑绑在它上面就没法在 local JVM 单测里跑——而这恰恰是最需要被测的一段
     *（下标错配 bug 的修复点）。收成「名字列表 + 标签列表 + 身份」三个纯参数即可测。
     *
     * @param names  各记录的名字（**文件顺序**）
     * @param voices 各记录的标签（**文件顺序**，与 names 一一对应）
     * @return 文件里的下标；找不到返回 null
     */
    internal fun locateIn(names: List<String>, voices: List<String>, identity: RoleIdentity): Int? {
        val target = norm(identity.name)
        if (target.isEmpty()) return null
        if (names.size != voices.size) return null
        val sameName = names.indices.filter { norm(names[it]) == target }
        if (sameName.isEmpty()) return null
        if (sameName.size == 1) return sameName[0]
        val voice = identity.voice.trim()
        if (voice.isNotEmpty()) {
            val byVoice = sameName.filter { voices[it].trim() == voice }
            if (byVoice.size == 1) return byVoice[0]
            if (byVoice.isNotEmpty()) return byVoice.getOrNull(identity.ordinal.coerceAtLeast(0))
        }
        return sameName.getOrNull(identity.ordinal.coerceAtLeast(0)) ?: sameName[0]
    }

    // ==================== 内置角色列表（Phase 1，拍板）====================
    // 角色管理页签换原生渲染后，app 端直接读写同一份数据。写入口径与插件
    // doDeleteCharacterOperation/重试路径同源：characterRecords.json + 当前书籍
    // shuming.<书名>.json + gengxin.json + characterRecords_backup.json 四写齐落，
    // 防止框架从备份/书籍存档把旧数据写回。

    /** 角色记录轻包装：保留未知字段（写回不丢），常用键给强类型访问器 */
    class RoleRecord internal constructor(val obj: JSONObject) {
        val name: String get() = obj.optString("name").trim()
        val voice: String get() = obj.optString("voice").trim()
        /** 插件音色模式下的音色显示名（voice 存插件音色 id 时用它回显） */
        val voiceName: String get() = obj.optString("voiceName").trim()
        val age: String get() = obj.optString("age").trim()
        val gender: String get() = obj.optString("gender").trim()
        val aliases: String get() = obj.optString("aliases").trim()
        val isMain: Boolean get() = age == "主角"
        fun setName(v: String) { obj.put("name", v) }
    }

    /** 读取全部角色记录（文件缺失/损坏返回空表）；记录顺序即文件顺序 */
    fun readRecords(tagRuleId: String): List<RoleRecord> {
        val f = recordsFile(tagRuleId)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { RoleRecord(it) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "readRecords failed: ${e.message}")
            emptyList()
        }
    }

    /** 当前书籍名（cunfang.txt；空/缺失/异常=「默认」），与插件 getCurrentBookName 同源 */
    fun readCurrentBook(tagRuleId: String): String {
        return try {
            File(File(BASE_DIR, tagRuleId), "cunfang.txt").readText().trim()
                .ifEmpty { "默认" }
        } catch (e: Exception) {
            "默认"
        }
    }

    /**
     * 落盘字段白名单（照插件 saveCharacterData / createGengxinFile：逐个手动复制这 7 个键，
     * 记录里的其他字段不会进文件）。`genderAgeHistory` 是框架侧的历史缓存，插件也保留。
     */
    private val STORED_FIELDS = listOf(
        "name", "aliases", "voice", "voiceName", "gender", "age", "usageCount", "genderAgeHistory"
    )

    /**
     * 按插件口径构造落盘对象：只保留白名单字段；`voice` **恒写**、缺省为空串
     * （插件 `voice: char.voice || ""`）；其余键源里没有就不写（JS 的 JSON.stringify 会丢掉
     * 值为 undefined 的键，键本身都不出现）。旧版整份序列化原始 JSONObject ⇒ 记录里夹带的
     * 任何字段都会被写回，与插件落盘形态不一致。
     */
    private fun storedRecord(src: JSONObject): JSONObject {
        val out = JSONObject()
        STORED_FIELDS.forEach { k ->
            if (k == "voice") {
                out.put(k, src.optString("voice"))
            } else if (src.has(k) && !src.isNull(k)) {
                out.put(k, src.get(k))
            }
        }
        return out
    }

    /**
     * 全量保存：characterRecords.json + 当前书籍存档 + gengxin.json + 备份，四写齐落。
     * （插件 saveCharacterData 同口径；落盘内容走 storedRecord 白名单。）
     */
    @Synchronized
    fun saveRecords(
        tagRuleId: String,
        records: List<RoleRecord>,
        /**
         * 允许把表写空。**只有「用户主动删到一条不剩」和「切到没有存档的新书」才该传 true**。
         * 其余一律 false：那样「0 条覆盖非空」会被拒（防整表被误清空）。
         * 不加这个参数的话，用户删最后一张卡会删不掉（列出 1 条 → 想清空 → 被闸拦死）。
         */
        allowEmpty: Boolean = false,
    ): Boolean {
        val dir = File(BASE_DIR, tagRuleId)
        if (!dir.exists()) return false
        return try {
            val arr = JSONArray()
            records.forEach { arr.put(storedRecord(it.obj)) }
            val json = arr.toString(2)
            val book = readCurrentBook(tagRuleId)
            // ===== 13-01：条数骤降保护（丢卡事故的第二道闸）=====
            // 事故形态：内存里只剩 3 张表，saveRecords 照样整份覆盖磁盘上的 20 张，
            // 于是「三天前建的卡」永久消失，用户看到的就是「列表被清空」。
            // 规则侧有几十个调用点（建档/扶正/合并/清理都会存），不可能逐个加判断，
            // 统一在**唯一的落盘出口**这里拦：新表比现有存档少一半以上时，
            // 先把旧内容留一份 timestamp 备份再写，并把这次骤降记进日志。
            // 不阻止写入（否则可能永久卡在坏表上），只保证「丢了还能捞回来、且查得到」。
            runCatching {
                val target = File(dir, "characterRecords.json")
                val oldText = if (target.exists()) target.readText() else ""
                if (oldText.isNotBlank()) {
                    val oldCount = JSONArray(oldText).length()
                    val newCount = arr.length()
                    if (oldCount >= 4 && newCount * 2 < oldCount) {
                        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                            .format(java.util.Date())
                        // 用 writeText 而不是 copyTo：copyTo 在目标已存在时会抛异常，
                        // 而这里绝不能因为「备份失败」把正常落盘一起带下去。
                        val keep = File(dir, "characterRecords.骤降前-$stamp.json")
                        keep.writeText(oldText)
                        fileLogger.warn {
                            "条数骤降：$oldCount → $newCount（book=$book），" +
                                "旧内容已留底 ${keep.name}。若不是用户主动删除，请查上一行写方。"
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "骤降保护检查失败（不影响正常落盘）: ${it.message}") }
            // ===== 13-13：写空保护（清空事故的最后一道闸）=====
            // 本次要写 0 条，而**主表或本书存档**任一还有卡 → 拒绝覆盖（主表/存档/backup 都不动）。
            // 为什么两处都看：主表可能已被前一步写成 []，此时只查主表会睡着，下一笔就把
            // 本书存档和 backup 一起覆盖掉（复核指出的漏判）。
            // 为什么拒绝时 **return false**：调用方（deleteRecordsBy / mergeCharacters 等）
            // 靠返回值判断是否落盘成功；返回 true 会让 UI 报「已删除」而磁盘没变（幽灵卡）。
            // 合法清空必须显式传 allowEmpty=true（用户删到最后一张 / 切到无存档的新书）。
            val __oldMasterCount = runCatching {
                JSONArray(File(dir, "characterRecords.json").readText()).length()
            }.getOrDefault(0)
            val __oldArchiveCount = runCatching {
                JSONArray(File(dir, "shuming.$book.json").readText()).length()
            }.getOrDefault(0)
            if (!allowEmpty && arr.length() == 0 && (__oldMasterCount > 0 || __oldArchiveCount > 0)) {
                fileLogger.warn {
                    "拒绝写空：book=$book 本次 0 条，但主表 $__oldMasterCount 条、本书存档 " +
                        "$__oldArchiveCount 条 → 不覆盖任何文件（如需清空请走删除角色）"
                }
                return false
            }
            File(dir, "characterRecords.json").writeText(json)
            File(dir, "shuming.$book.json").writeText(json)
            writeGengxinEnvelope(dir, json)
            File(dir, "characterRecords_backup.json").writeText(json)
            Log.i(TAG, "saveRecords: ${records.size} records (book=$book, 4 files)")
            fileLogger.info { "saveRecords(book=$book, n=${records.size}) -> characterRecords+shuming.$book+gengxin(信封)+backup 四写" }
            true
        } catch (e: Exception) {
            Log.w(TAG, "saveRecords failed: ${e.message}")
            false
        }
    }

    /**
     * 角色身份：显示层用它唯一指向一条记录。
     *
     * ⚠️ 11-19 新增。角色列表冻结显示顺序后**显示下标 ≠ 文件下标**（规则一直在用
     * moveRecordToTop 改文件顺序），下标不能再当身份用——一律改用「名字 + 当前标签」。
     *
     * @param name 角色名
     * @param voice 该角色当前的标签（同名多条时用于二次区分）
     * @param ordinal 同名同标签时的第几条（从 0 起）。同角色名+同标签的多条记录确实存在
     *   （插件 `+添加角色` 不查重、框架 AI 规则回写都可能造出），删除时要能各删各的，
     *   故留这个序号兜底；常规情况（同名不同标签或名字唯一）用不到。
     */
    data class RoleIdentity(
        val name: String,
        val voice: String = "",
        val ordinal: Int = 0,
    )

    /**
     * 删除角色——**按角色身份**（名字 + 当前标签）定位后删。
     *
     * 沿革：①最初按**名字**删（`filter { it.name !in names }`）——文件里存在同名两条时，
     * 想删其一结果两条一起没了（插件侧 `+添加角色` 不查重、框架 AI 规则回写记录都可能造出同名）；
     * ②后改按**文件下标**删——但 11-19 冻结显示顺序后显示下标 ≠ 文件下标，会删错人；
     * ③现按**身份**删，兼顾两者：同名不同标签能各删各的，同名同标签取第一条。
     * 成功返回删掉的条数。
     */
    @Synchronized
    fun deleteRecordsBy(tagRuleId: String, identities: List<RoleIdentity>): Int {
        if (identities.isEmpty()) return 0
        val records = readRecords(tagRuleId).toMutableList()
        var removed = 0
        identities.forEach { id ->
            val idx = locateRecord(records, id.name, id.voice) ?: return@forEach
            records.removeAt(idx)
            removed++
        }
        if (removed > 0 && saveRecords(tagRuleId, records, allowEmpty = true)) return removed
        return 0
    }

    /**
     * 设为主角——**只改标记的那一条**（照插件 setAsMainCharacter：`characterRecords[longPressedIndex]`
     * 单个对象；旧版按名字改、同名两条会一起变主角）。age="主角" + usageCount=100 同字段同值。
     *
     * ⚠️ 11-19 改按**角色名**定位（不再用下标）：角色列表冻结显示顺序后，
     * 显示下标 ≠ 文件下标，按下标会改到别的角色（同 rerollVoice 的坑）。
     */
    @Synchronized
    fun setMainCharacterAt(tagRuleId: String, name: String, currentVoice: String = ""): Boolean {
        val records = readRecords(tagRuleId)
        val idx = locateRecord(records, name, currentVoice) ?: return false
        val rec = records[idx]
        rec.obj.put("age", "主角")
        rec.obj.put("usageCount", 100)
        return saveRecords(tagRuleId, records)
    }

    // ==================== 合并 / 释放（与插件 mergeCharacter 同字段口径）====================
    // 合并的表示：被并入角色的名字追加进目标记录的 aliases（'|' 分隔），被并入记录删除。

    /** 拆别名（与插件 splitAliases 同口径：半角|和全角｜都算分隔符） */
    fun splitAliases(aliasesStr: String): List<String> =
        aliasesStr.split('|', '｜').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * 合并：把被并角色并入 [targetName]（收进它的 aliases，被并记录删除）。
     *
     * 别名集合照插件 doMergeOperation 逐条收集：**目标有 aliases 就收它的 aliases、没有才退回它自己的主名**；
     * 每个被并记录同样「有别名收别名、没别名退回自己的主名」。收集后按 norm 去重、`|` 连接
     * （插件用对象键去重，顺序=首次出现）。
     *
     * ⚠️ 旧版只收目标的别名 + 被并记录的**名字**，完全不读被并记录自己的 aliases：
     * 把「带别名 a1、a2 的角色」并进去之后，按 a1 朗读匹配/搜索都找不到目标了（别名丢了）。
     * 目标不存在返回 0；返回被并掉的记录数。
     */
    @Synchronized
    fun mergeCharacters(tagRuleId: String, targetName: String, mergeNames: Set<String>): Int {
        if (targetName.isBlank() || mergeNames.isEmpty()) return 0
        val records = readRecords(tagRuleId)
        val target = records.firstOrNull { it.name == targetName } ?: return 0
        val merged = LinkedHashSet<String>()
        val targetAliases = splitAliases(target.aliases)
        if (targetAliases.isNotEmpty()) targetAliases.forEach { merged.add(norm(it)) }
        else merged.add(norm(target.name))
        records.forEach { r ->
            if (r === target || r.name !in mergeNames) return@forEach
            val a = splitAliases(r.aliases)
            if (a.isNotEmpty()) a.forEach { merged.add(norm(it)) } else merged.add(norm(r.name))
        }
        target.obj.put("aliases", merged.joinToString("|"))
        val kept = records.filter { r -> r === target || r.name !in mergeNames }
        val added = records.size - kept.size
        return if (saveRecords(tagRuleId, kept)) added else 0
    }

    // ==================== 书籍管理（liebiao.json / cunfang.txt / shuming.<书>.json）====================

    private fun dir(tagRuleId: String) = File(BASE_DIR, tagRuleId)
    private fun bookListFile(tagRuleId: String) = File(dir(tagRuleId), "liebiao.json")
    private fun currentBookFile(tagRuleId: String) = File(dir(tagRuleId), "cunfang.txt")

    /** 角色名指纹：排序后的名字（经 norm）用 \u0001 拼接。判断两份表是否同一批人，与顺序/其它字段无关。 */
    private fun recordNamesKey(json: String): String? = try {
        val arr = JSONArray(json)
        val names = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val n = arr.optJSONObject(i)?.optString("name")?.trim() ?: ""
            if (n.isNotEmpty()) names.add(norm(n))
        }
        names.sort()
        names.joinToString("\u0001")
    } catch (e: Exception) {
        null
    }

    /**
     * 按磁盘内容实证「主表 characterRecords.json 现在装的是哪本书」。
     *
     * 为什么要它：App 的 switchBook 旧版切书时只改 cunfang.txt 与主表内容，
     * 于是真机出现过错位：cunfang=《强占男配》而主表内容其实属于另一本书。
     * 仅凭 cunfang 判归属会把主表内容张冠李戴，进而「按当前书存档恢复」时用错的表。
     *
     * 判据：主表内容若与某本书的按书存档**逐名完全一致**，那它一定属于那本（比侧车硬）。
     * 依次核对 侧车 → cunfang → 传入候选。返回 Pair(书, 是否内容实证命中)：
     * matched=true 才是可信归属；false 表示只是退回侧车/cunfang 的猜测（空表或与任何存档都不同）。
     */
    private fun resolveMasterBook(tagRuleId: String, reqBook: String): Pair<String, Boolean> {
        val d = dir(tagRuleId)
        // 13-14（用户令「跟 Z3.5 一样，别多加文件」）：归属不靠任何附加文件，只靠内容实证。
        // 归属只靠两个事实：cunfang（打开哪本）+ 主表内容与各书存档逐名比对（更硬）。
        val current = readCurrentBook(tagRuleId)
        val cand = current
        val master = runCatching { File(d, "characterRecords.json").readText().trim() }.getOrDefault("")
        if (master.isEmpty() || master == "[]") return cand to false
        val masterKey = recordNamesKey(master) ?: return cand to false
        if (masterKey.isEmpty()) return cand to false
        val seen = HashSet<String>()
        for (b in listOf(current, reqBook) + readBookList(tagRuleId)) {
            val bb = b.trim()
            if (bb.isEmpty() || !seen.add(norm(bb))) continue
            val arc = runCatching { File(d, "shuming.$bb.json").readText().trim() }.getOrDefault("")
            if (arc.isEmpty() || arc == "[]") continue
            val arcKey = recordNamesKey(arc) ?: continue
            if (arcKey.isNotEmpty() && arcKey == masterKey) return bb to true
        }
        return cand to false
    }

    /** 原样读 liebiao.json（trim、丢空项，**不去重不兜底**）；缺失/损坏返回空表 */
    private fun rawBookList(tagRuleId: String): List<String> = try {
        val f = bookListFile(tagRuleId)
        if (!f.exists()) emptyList() else {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
        }
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * 书籍列表（照插件 getBookList：**直读 liebiao.json**；缺失/损坏回落 ["默认"]）。
     * 去重照 removeDuplicateBooks：按 norm 判重、保留首次出现（历史脏数据在读取时自愈）。
     *
     * ⚠️ 这里**不做**「当前书不在列表就补上」的注入——插件 getBookList 就是直读文件，
     * 那条兜底是旧版自加的（且是**头插**、读时不留痕），正是书籍改名出现重复的土壤。
     * 当前书的登记交给 initializeFileSystem（进角色页时一次，**追加到末尾并落盘**）。
     */
    fun readBookList(tagRuleId: String): List<String> {
        val raw = rawBookList(tagRuleId)
        if (raw.isEmpty()) return listOf("默认")
        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>(raw.size)
        raw.forEach { if (seen.add(norm(it))) out.add(it) }
        return out
    }

    /**
     * 启动自愈（照插件 initializeFileSystem，进入角色页时执行一次）：
     * ① cunfang.txt 为空 → 写「默认」；当前书名一律以 cunfang 为准
     * ② characterRecords.json 有内容 → 同步进 `shuming.<当前书>.json`（框架切换书籍后存档要跟上）
     * ③ liebiao.json：当前书不在列表 → **追加到末尾**；保证「默认」在列表；去重；
     *    **仅在有变更时**写回（插件 needSave 口径）
     * ④ 不清理「没有 shuming 文件的书名」（插件同款注释：AI 规则生成的书名可能还没存档，
     *    按文件存在性清理会把多本书误删成一本）
     * 返回是否写回了 liebiao.json。
     *
     * ## ② 为什么改成「有条件的同步」（13-01，丢卡事故修复）
     *
     * 原实现是**无条件覆盖**：只要主表非空，就整份写进 `shuming.<cunfang>.json`。
     * 这在「主表内容不属于 cunfang 那本书」时就是数据破坏——
     * 真机 12-13 02:15 的状态正是如此：cunfang 指《强占男配》，主表也是《强占男配》13 条，
     * 但主表内容其实属于另一本书（13-14 起不再有侧车文件，归属靠内容逐名比对实证）。此时一旦切回该书
     * 再进角色页，就会用这 13 条覆盖掉《新婚备孕》原有的存档 → 用户看到「列表被清空」，
     * 缺的卡在后续朗读中被当成新角色重新建档、重新分配音色。
     *
     * 判据换成**按磁盘内容实证归属**（resolveMasterBook），不再单信侧车——侧车只有规则写，
     * App 旧版 switchBook 不写它会滞后（真机现状即是：cunfang/主表=强占、侧车=新婚）。
     *   · 主表内容与**别的书**存档逐名一致（实证命中且书不同）→ 主表是串入的别人内容：
     *     **不覆盖当前书存档**，反而用当前书存档把主表恢复回来（角色页展示本书的人）；
     *   · 归属当前书 / 无从判断（空表、或与任何存档都不同）→ 主表 → 当前书存档（内容相同则不重写）。
     *
     * 注：规则侧 13-01 已同步改成「主表 = 唯一数据源、按书存档只写不读」，
     * 但 `saveRecords`/`switchBook` 仍会写按书存档，所以这条校验依然必要——
     * 它是这条链上最后一处能整份覆盖好书存档的地方。
     */
    @Synchronized
    fun initializeFileSystem(tagRuleId: String): Boolean {
        val d = File(BASE_DIR, tagRuleId)
        if (!d.exists()) return false
        return try {
            // ① cunfang
            val raw = runCatching { currentBookFile(tagRuleId).readText() }.getOrDefault("").trim()
            val current = raw.ifEmpty { "默认" }
            if (raw.isEmpty()) runCatching { currentBookFile(tagRuleId).writeText("默认") }
            // ② 主表 characterRecords ↔ shuming.<当前书>（内容实证归属，见 KDoc）
            runCatching {
                val cd = File(d, "characterRecords.json")
                val target = File(d, "shuming.$current.json")
                if (!cd.exists()) return@runCatching
                val txt = cd.readText()
                if (txt.isBlank()) return@runCatching
                val (masterBook, matched) = runCatching { resolveMasterBook(tagRuleId, current) }
                    .getOrDefault(current to false)
                // 主表内容若**实证**属于别的书（matched 且书不同）→ 串书遗留：
                // 绝不能把它写进当前书存档（会覆盖好书）；反而用当前书存档把主表恢复回来，
                // 让角色页展示当前书自己的人。主表里那份（别的书的内容）已在它自己书存档里，
                // 丢不掉。当前书又没可用存档时，宁可不动主表，等规则搬表。
                if (matched && norm(masterBook) != norm(current)) {
                    val curArc = runCatching { target.readText().trim() }.getOrDefault("")
                    if (curArc.isNotEmpty() && curArc != "[]") {
                        cd.writeText(curArc)
                        fileLogger.warn {
                            "主表内容实证属于《$masterBook》，与当前书《$current》不符 → " +
                                "已按当前书存档恢复主表（${runCatching { JSONArray(curArc).length() }.getOrDefault(-1)} 条）"
                        }
                    } else {
                        fileLogger.info {
                            "主表内容实证属于《$masterBook》，与当前书《$current》不符，但当前书无可用存档 → 不动主表"
                        }
                    }
                    return@runCatching
                }
                // 归属当前书 / 或无从判断（空表、或与任何存档都不同）→ 维持原同步：主表 → 当前书存档
                // 内容相同就不重写（避免每次进页面都动 mtime）。
                val targetSame = runCatching {
                    target.exists() && JSONArray(target.readText()).toString() == JSONArray(txt).toString()
                }.getOrDefault(false)
                if (!targetSame) target.writeText(txt)
            }
            // ③ liebiao 补全
            val rawBooks = rawBookList(tagRuleId)
            val books = readBookList(tagRuleId).toMutableList()
            var need = books.size != rawBooks.size            // 读时有重复被折叠 → 需要落盘自愈
            if (current != "默认" && books.none { norm(it) == norm(current) }) { books.add(current); need = true }
            if (books.none { norm(it) == "默认" }) { books.add("默认"); need = true }
            if (need) saveBookList(tagRuleId, books)
            Log.i(TAG, "initializeFileSystem: book=$current, needSave=$need, list=$books")
            need
        } catch (e: Exception) {
            Log.w(TAG, "initializeFileSystem failed: ${e.message}")
            false
        }
    }

    private fun saveBookList(tagRuleId: String, books: List<String>): Boolean = try {
        val arr = JSONArray()
        books.forEach { arr.put(it) }
        bookListFile(tagRuleId).writeText(arr.toString(2))
        true
    } catch (e: Exception) {
        Log.w(TAG, "saveBookList failed: ${e.message}")
        false
    }

    /**
     * 切换书籍（与插件 switchBook 同流程）：
     * 当前记录先落盘（saveRecords 四写）→ 读 shuming.<新书>.json（无存档=空表）→
     * 写 characterRecords/gengxin/backup 三份 → cunfang.txt=新书 → liebiao.json 补录新书。
     */
    @Synchronized
    fun switchBook(tagRuleId: String, newBook: String): Boolean {
        if (newBook.isBlank()) return false
        val d = dir(tagRuleId)
        if (!d.exists()) return false
        return try {
            val oldBook = readCurrentBook(tagRuleId)
            if (oldBook == newBook) return true
            // 当前记录先按旧书名归档（四写）
            saveRecords(tagRuleId, readRecords(tagRuleId))
            // 读新书存档（缺失=空表）
            val data = runCatching { File(d, "shuming.$newBook.json").readText() }.getOrNull()
            val arr = if (data.isNullOrBlank() || data.trim() == "[]") JSONArray() else JSONArray(data)
            val json = arr.toString(2)
            File(d, "characterRecords.json").writeText(json)
            writeGengxinEnvelope(d, json)
            File(d, "characterRecords_backup.json").writeText(json)
            // 11-20：邮筒写方留痕——切书瞬间写邮筒是 03:30:40「别书角色进邮筒」的头号
            // 嫌疑路径。注意信封章取的是**旧书**（cunfang.txt 此刻还没切），与旧数据流一致：
            // 邮筒装的就是旧书视角的表，规则侧验章时 data.json 已是新书 → 必不一致 → 丢弃，
            // 正是信封要拦的场景；正常（非换书窗口）写方章与消费时书名一致 → 放行。
            fileLogger.info { "switchBook($oldBook -> $newBook, n=${arr.length()}) -> characterRecords+gengxin(信封,章=旧书$oldBook)+backup 三写" }
            currentBookFile(tagRuleId).writeText(newBook)
            // 13-01：切书后同步盖主表归属侧车。
            // 规则侧 `ensureBookSynced` 靠这个文件判断「主表现在装的是哪本书」来决定要不要搬表。
            // 这里不写的话，App 切完书后会出现「cunfang=新书、侧车=旧书」的错位，
            // 规则下一笔就会误判成「还没切」→ 把新书内容备份进旧书存档（覆盖好书）。
            // 规则侧另有「cunfang 已等于本笔书名就不再搬表」的兜底，两处配合才彻底。
            // 补录用**追加**（照插件 updateBookList 的 push；旧版头插，与插件顺序不一致）
            val books = readBookList(tagRuleId).toMutableList()
            if (books.none { norm(it) == norm(newBook) }) books.add(newBook)
            saveBookList(tagRuleId, books)
            Log.i(TAG, "switchBook: $oldBook -> $newBook (${arr.length()} records)")
            // 12-17：换书后当前书可能留着失效标签，强制重扫一次（见 InvalidVoiceReassigner.onBookSwitched）
            InvalidVoiceReassigner.onBookSwitched()
            true
        } catch (e: Exception) {
            Log.w(TAG, "switchBook failed: ${e.message}")
            false
        }
    }

    /** 新增书籍：liebiao.json 补录 + 建空存档；重名返回 false */
    fun addBook(tagRuleId: String, name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        val books = readBookList(tagRuleId)
        if (n in books) return false
        if (!saveBookList(tagRuleId, books + n)) return false
        runCatching { File(dir(tagRuleId), "shuming.$n.json").writeText("[]") }
        return true
    }

    // ==================== 1:1 复刻补充（对照 角色管理v10 插件函数）====================

    /**
     * 规范化比较（照插件 normalizeString：**去零宽字符 + 去首尾空白 + 转小写**）。
     * 零宽字符（\u200B-\u200D、\uFEFF）常被输入法悄悄插进名字/书名，肉眼和 `==` 都看不出来；
     * 只差大小写的拉丁文名也会被判成两个不同的人。这两条在中文场景下不会误合并，故按原版对齐
     * （影响面很广：改名、删除、去重、成员比较都用它）。
     */
    private fun norm(s: String): String =
        s.replace(Regex("[\u200B-\u200D\uFEFF]"), "").trim().lowercase()

    /**
     * 修改当前书名（照插件 renameCurrentBook 三阶段）：
     * ①liebiao.json 重建——先读旧列表 → 过滤掉**全部**旧名与**全部**新名 → 新名落回旧名
     *   原位置（保序，列表必含「默认」）→ **然后**才写 cunfang.txt=新书名
     * ②shuming.旧.json → shuming.新.json 迁移（旧文件删除，失败覆写空）
     * ③characterRecords.json + characterRecords_backup.json 重写为新书数据
     *
     * ⚠️ 本次修复的两点（「改了书名点列表出现一个修改后的、一个修改前的，
     * 再修改一次又出来个新名」）：
     * ① 旧版 readBookList 带「当前书不在列表 → 补到头部」的兜底，而旧版**先把 cunfang 写
     *    成新名再读列表** ⇒ 新名被当成"当前书但不在列表"补了一次，随后又把旧名项换成新名
     *    ⇒ 新名出现两遍（该兜底已删除，见 readBookList KDoc）；
     * ② 旧版 indexOfFirst 只换第一处，旧名一旦有多条就永远留在列表里 —— 每改一次名字列表
     *    就长一条。
     * 插件原版是「过滤掉全部旧名 + 全部新名 → push 新名」，不依赖 cunfang 读取，故无此问题。
     */
    fun renameCurrentBook(tagRuleId: String, newBookName: String): Boolean {
        val n = newBookName.trim()
        if (n.isEmpty()) return false
        val d = dir(tagRuleId)
        if (!d.exists()) return false
        val current = readCurrentBook(tagRuleId)
        if (n == current) return true
        return try {
            // ① liebiao 重建 + cunfang（先读列表、后写 cunfang，理由见 KDoc）
            val old = readBookList(tagRuleId)
            val cNorm = norm(current)
            val nNorm = norm(n)
            val at = old.indexOfFirst { norm(it) == cNorm }
            val books = ArrayList<String>(old.size + 1)
            old.forEachIndexed { i, b ->
                val bn = norm(b)
                if (bn == nNorm) return@forEachIndexed        // 列表已有同名项 → 丢弃，末尾统一补一条
                if (bn == cNorm) {
                    if (i == at) books.add(n)                 // 旧名首处就地替换为新名（保序）
                } else {
                    books.add(b)
                }
            }
            if (books.none { norm(it) == nNorm }) books.add(n)   // 旧名不在列表（异常数据）→ 追加
            if (books.none { norm(it) == "默认" }) books.add("默认")
            currentBookFile(tagRuleId).writeText(n)
            saveBookList(tagRuleId, books)
            // ② 存档迁移
            val bookData = runCatching { File(d, "shuming.$current.json").readText() }.getOrNull()
            if (bookData != null) {
                File(d, "shuming.$n.json").writeText(bookData)
                if (!File(d, "shuming.$current.json").delete()) {
                    runCatching { File(d, "shuming.$current.json").writeText("[]") }
                }
            }
            // ③ 主文件重写
            val data = bookData ?: "[]"
            File(d, "characterRecords.json").writeText(data)
            File(d, "characterRecords_backup.json").writeText(data)
            Log.i(TAG, "renameCurrentBook: $current -> $n")
            true
        } catch (e: Exception) {
            Log.w(TAG, "renameCurrentBook failed: ${e.message}")
            false
        }
    }

    /**
     * 多选删除书籍（照插件 deleteMultipleBooks）：清单移除 + 存档删除（失败覆写空）；
     * 若删除含当前书 → cunfang=默认 + 载入默认存档写回 characterRecords/gengxin。
     * 返回 (成功删除数, 当前书是否被删)
     */
    fun deleteBooks(tagRuleId: String, books: Set<String>): Pair<Int, Boolean> {
        if (books.isEmpty()) return 0 to false
        val d = dir(tagRuleId)
        if (!d.exists()) return 0 to false
        return try {
            val current = readCurrentBook(tagRuleId)
            val currentDeleted = books.any { norm(it) == norm(current) }
            // 清单移除
            val remain = readBookList(tagRuleId).filter { b -> books.none { norm(it) == norm(b) } }
            saveBookList(tagRuleId, remain)
            // 当前书被删 → 切默认并载入默认存档
            if (currentDeleted) {
                currentBookFile(tagRuleId).writeText("默认")
                val defData = runCatching { File(d, "shuming.默认.json").readText() }.getOrNull()
                val payload = if (defData.isNullOrBlank()) "[]" else defData
                File(d, "characterRecords.json").writeText(payload)
                writeGengxinEnvelope(d, payload)
                // 11-20：邮筒写方留痕——删书切默认也动邮筒（信封章=删书后 cunfang 已写「默认」前的读值？此处 currentBookFile 在上面一行已写「默认」，章即「默认」）
                fileLogger.info { "deleteBooks(currentDeleted, -> 默认, n=${if (payload == "[]") 0 else JSONArray(payload).length()}) -> characterRecords+gengxin(信封,章=默认) 二写" }
            }
            // 删存档
            var deleted = 0
            books.forEach { b ->
                val f = File(d, "shuming.$b.json")
                if (f.exists() && f.delete()) deleted++ else runCatching { f.writeText("[]") }
                deleted // 计数以清单移除为准，这里只兜底
            }
            Log.i(TAG, "deleteBooks: $books (currentDeleted=$currentDeleted)")
            books.size to currentDeleted
        } catch (e: Exception) {
            Log.w(TAG, "deleteBooks failed: ${e.message}")
            0 to false
        }
    }

    /**
     * 新建角色记录。voice 传什么存什么：
     * - 添加角色绑定链路传**标签 id**，与换声/rebind 同口径；
     * - 「释放并固定」（从已有角色解绑别名、另立门户）不走本函数，见下方 releaseAndFix。
     * 字段与插入位置照插件 `+添加角色`（5288-5299）：`{name, aliases:"", voice, usageCount:100,
     * gender:"未知", age:"未知"}` 并 `unshift` 到**列表头部**（旧版 add 到尾部，新角色会掉到最底）。
     * 同名记录已存在返回 false（插件不查重，这条是本 App 自加的防呆，配 role_add_char_exists 提示）。 */
    @Synchronized
    fun addCharacter(tagRuleId: String, name: String, voice: String): Boolean {
        val n = name.trim()
        if (n.isEmpty() || voice.isBlank()) return false
        val records = readRecords(tagRuleId)
        if (records.any { norm(it.name) == norm(n) }) return false
        val fresh = JSONObject()
        fresh.put("name", n)
        fresh.put("aliases", "")
        fresh.put("voice", voice.trim())
        fresh.put("usageCount", 100)
        fresh.put("gender", "未知")
        fresh.put("age", "未知")
        val out = records.toMutableList()
        out.add(0, RoleRecord(fresh))
        return saveRecords(tagRuleId, out)
    }

    /**
     * 多行名称编辑保存（照插件 showEditCharacterDialog）：names[0]=主名，其余=aliases。
     * - names 先 trim 去空、**再去重**（插件 `names.indexOf(txt) === -1` 才 push；旧版不去重，
     *   同一个名字录两遍会写进 aliases 两条）
     * - **只改定位到的那一条**（旧版按名字改，同名两条会一起被改；再版按文件下标，
     *   但 11-19 冻结显示顺序后显示下标 ≠ 文件下标，会改到别的角色——现按**身份**定位）
     * - 主名与其他记录重名（排除自己这条）返回 false
     */
    @Synchronized
    fun editCharacterNames(tagRuleId: String, identity: RoleIdentity, names: List<String>): Boolean {
        val cleaned = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) return false
        val records = readRecords(tagRuleId)
        val index = locateRecord(records, identity.name, identity.voice) ?: return false
        val rec = records[index]
        val mainName = cleaned[0]
        for (i in records.indices) {
            if (i != index && norm(records[i].name) == norm(mainName)) return false
        }
        rec.setName(mainName)
        rec.obj.put("aliases", cleaned.drop(1).joinToString("|"))
        return saveRecords(tagRuleId, records)
    }

    /**
     * 释放并固定单个名字（照插件 doReleaseOperation「释放并固定」）：
     * 从 [ownerName] 移除该名字（主名被移除时 aliases 首个顶上，记录空了则删除）；
     * 已存在同名记录 → voice=voiceTag + usageCount=100；否则紧随原记录位置新建
     * {name, aliases:"", voice=voiceTag, gender:"", age:"", usageCount:100}。
     *
     * [voiceTag] 传**发音人标签 id**（如「女青年01」）：由换声弹窗直接选发音人。
     * 早期走关键词弹窗时传的是裸关键词（如「女青年」），与本 App「voice=tag id」口径不符、
     * 朗读时匹配不上，已随关键词弹窗一并下线。
     */
    @Synchronized
    fun releaseAndFix(tagRuleId: String, ownerName: String, name: String, voiceTag: String): Boolean {
        if (ownerName.isBlank() || name.isBlank() || voiceTag.isBlank()) return false
        val records = readRecords(tagRuleId).toMutableList()
        val ownerIdx = records.indexOfFirst { norm(it.name) == norm(ownerName) }
        if (ownerIdx < 0) return false
        val owner = records[ownerIdx]
        var charRemoved = false
        if (norm(name) == norm(owner.name)) {
            val liveAliases = splitAliases(owner.aliases).filter { norm(it) != norm(name) }.distinct()
            if (liveAliases.isNotEmpty()) {
                owner.setName(liveAliases[0])
                owner.obj.put("aliases", liveAliases.joinToString("|"))
            } else {
                records.removeAt(ownerIdx)
                charRemoved = true
            }
        } else {
            val rest = splitAliases(owner.aliases).filter { norm(it) != norm(name) }.distinct()
            owner.obj.put("aliases", rest.joinToString("|"))
        }
        // 已存在同名独立记录 → 固定其发音人；否则新建
        val existIdx = records.indexOfFirst { norm(it.name) == norm(name) }
        if (existIdx >= 0) {
            records[existIdx].obj.put("voice", voiceTag.trim())
            records[existIdx].obj.put("usageCount", 100)
        } else {
            val fresh = JSONObject()
            fresh.put("name", name)
            fresh.put("aliases", "")
            fresh.put("voice", voiceTag.trim())
            fresh.put("gender", "")
            fresh.put("age", "")
            fresh.put("usageCount", 100)
            records.add(if (charRemoved) ownerIdx.coerceAtMost(records.size) else ownerIdx + 1, RoleRecord(fresh))
        }
        return saveRecords(tagRuleId, records)
    }

    /** 删除名字（照插件 doReleaseOperation「删除」）：从主名/别名移除，记录空了删除整个记录 */
    @Synchronized
    fun removeNameFromRecord(tagRuleId: String, ownerName: String, name: String): Boolean {
        val records = readRecords(tagRuleId).toMutableList()
        val ownerIdx = records.indexOfFirst { norm(it.name) == norm(ownerName) }
        if (ownerIdx < 0) return false
        val owner = records[ownerIdx]
        if (norm(name) == norm(owner.name)) {
            val liveAliases = splitAliases(owner.aliases).filter { norm(it) != norm(name) }.distinct()
            if (liveAliases.isNotEmpty()) {
                owner.setName(liveAliases[0])
                owner.obj.put("aliases", liveAliases.joinToString("|"))
            } else {
                records.removeAt(ownerIdx)
            }
        } else {
            val rest = splitAliases(owner.aliases).filter { norm(it) != norm(name) }.distinct()
            if (rest.size == splitAliases(owner.aliases).size) return false
            owner.obj.put("aliases", rest.joinToString("|"))
        }
        // allowEmpty=true：用户主动删名，删到一条不剩也是合法（否则最后一张卡删不掉）
        return saveRecords(tagRuleId, records, allowEmpty = true)
    }

    // ==================== 全量备份/恢复（照插件 backupAllFilesToData / restoreAllFilesFromData）====================
    // 插件把备份存 ttsrv.tts.data.backupTest（插件数据域）；native 版存同目录 fullBackup.json。
    // 自动备份开关存 autoBackupEnable.txt（"1"/"0"），进角色页时执行（对应插件 onLoadUI 初始化）。

    private fun backupFile(tagRuleId: String) = File(dir(tagRuleId), "fullBackup.json")

    /** 还原前自动留的现场（还原是覆盖式，没有第二份可退；只留最近一次） */
    private fun beforeRestoreFile(tagRuleId: String) = File(dir(tagRuleId), "fullBackup.before.json")
    private fun autoBackupFlagFile(tagRuleId: String) = File(dir(tagRuleId), "autoBackupEnable.txt")

    /** 备份概况（界面用来摆「备份于 X · N 个文件」）；无备份或损坏返回 null */
    data class BackupInfo(val time: String, val fileCount: Int)

    /** 自动备份开关读取（"1"=开） */
    fun readAutoBackupEnabled(tagRuleId: String): Boolean = try {
        autoBackupFlagFile(tagRuleId).readText().trim() == "1"
    } catch (e: Exception) {
        false
    }

    /** 自动备份开关写入 */
    fun writeAutoBackupEnabled(tagRuleId: String, enabled: Boolean): Boolean = try {
        val d = dir(tagRuleId)
        if (!d.exists()) d.mkdirs()
        autoBackupFlagFile(tagRuleId).writeText(if (enabled) "1" else "0")
        true
    } catch (e: Exception) {
        Log.w(TAG, "writeAutoBackupEnabled failed: ${e.message}")
        false
    }

    /** 备份用：逐条去掉 genderAgeHistory 再序列化（照插件 backupAllFilesToData 的过滤 + 紧凑 JSON） */
    private fun stripGenderAgeHistory(json: String): String = try {
        val arr = JSONArray(json)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            o.remove("genderAgeHistory")
            out.put(o)
        }
        out.toString()
    } catch (e: Exception) {
        json
    }

    /**
     * 备份概况读取（时间 + 文件数），界面用来摆「备份于 X · N 个文件」。
     * 时间取**文件自身的修改时间**，不写进备份内容——手动/自动备份因此完全同构，
     * 备份文件里只有数据本身（`__` 开头的键仍按老口径跳过，兼容旧备份）。
     */
    fun readBackupInfo(tagRuleId: String): BackupInfo? = try {
        val f = backupFile(tagRuleId)
        if (!f.exists()) null else {
            val map = JSONObject(f.readText())
            var n = 0
            val names = map.keys()
            while (names.hasNext()) if (!names.next().startsWith("__")) n++
            val t = f.lastModified()
            val time =
                if (t <= 0) "" else java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(java.util.Date(t))
            BackupInfo(time, n)
        }
    } catch (e: Exception) {
        null
    }

    /** 把当前目录的核心文件 + 全部书籍存档写进 dst，返回文件数 */
    private fun writeBackup(tagRuleId: String, dst: File): Int {
        val d = dir(tagRuleId)
        if (!d.exists()) return 0
        return try {
            // ⚠️ 不写备份时间等元数据：文件里只有「文件名→内容」。
            // 手动备份与自动备份因此写出的东西完全同构（同一份 fullBackup.json 互相覆盖也不出岔），
            // 界面要的时间从文件修改时间取（见 readBackupInfo）。
            val map = JSONObject()
            // 核心文件（照插件 backupAllFilesToData 的 8 项：运行时同步副本
            // gengxin.json / miyue_backup.txt / characterRecords_backup.json 不入备份）。
            // ⚠️ 旧版清单少了 voice_marks.json 与 custom_keywords.json ⇒ 备份→改动→恢复之后，
            // ❤️🚶😈 语音标记与自定义关键词回到**现场值**而不是备份值；模型接口中心.json 是本地
            // 多备的（无害，恢复时接口中心一并回滚反而更自洽）。旧名 api_center.json 留在清单里
            // 是为了迁移前/旧版现场的目录也能被备全（applyBackup 恢复时重映射回新名）。
            // （custom_keywords.json 09-14 起 App 侧不再读写（自定义关键词功能下线），仍留在
            //   清单里是为了「整目录现场快照」语义与插件侧互通，不影响备份内容。）
            listOf(
                "characterRecords.json", "liebiao.json", "miyue.txt", "cunfang.txt",
                "fayinren.json", "voice_marks.json", "key_list.json", "custom_keywords.json",
                KeyListFile.CENTER_FILE_NAME, KeyListFile.LEGACY_CENTER_FILE_NAME
            ).forEach { fn ->
                val f = File(d, fn)
                if (f.exists()) {
                    val txt = f.readText()
                    // 角色数据按插件口径去掉 genderAgeHistory 再落备（框架侧历史缓存，备份不需要）
                    map.put(fn, if (fn == "characterRecords.json") stripGenderAgeHistory(txt) else txt)
                }
            }
            // 全部书籍存档
            d.listFiles()?.filter { it.name.startsWith("shuming.") && it.name.endsWith(".json") }?.forEach { f ->
                map.put(f.name, f.readText())
            }
            dst.writeText(map.toString())
            map.length()   // 对外报的就是文件数
        } catch (e: Exception) {
            Log.w(TAG, "writeBackup failed: ${e.message}")
            0
        }
    }

    /** 备份全部文件到 fullBackup.json（核心文件+全部书籍存档），返回文件数 */
    fun backupAllFiles(tagRuleId: String): Int = writeBackup(tagRuleId, backupFile(tagRuleId))

    /**
     * 把一份备份写回目录（**覆盖式**）；返回写入文件数，无备份/损坏返回 -1。
     * 写回后必须补两件事，否则会出现「界面还原了、朗读链没还原」：
     * ① characterRecords → gengxin.json（朗读规则内存 ← 文件的唯一通道）；
     * ② miyue.txt → miyue 三写。gengxin.txt / miyue_backup.txt 是运行时副本、不在备份清单里，
     *    不补就留着旧值，而规则正是从 gengxin.txt 同步 apiKey 的。
     */
    private fun applyBackup(tagRuleId: String, f: File): Int {
        val d = dir(tagRuleId)
        if (!d.exists() || !f.exists()) return -1
        return try {
            val map = JSONObject(f.readText())
            var n = 0
            map.keys().forEach { fn ->
                if (!fn.startsWith("__")) {
                    // 旧名重映射：旧备份里的 api_center.json 恢复时写进 模型接口中心.json，
                    // 否则现场新名文件还在、恢复值被晾在旧名文件里读不到（接口白还原）
                    val target =
                        if (fn == KeyListFile.LEGACY_CENTER_FILE_NAME) KeyListFile.CENTER_FILE_NAME else fn
                    runCatching { File(d, target).writeText(map.optString(fn)) }.onSuccess { n++ }
                }
            }
            val rec = map.optString("characterRecords.json")
            if (rec.isNotEmpty()) runCatching { writeGengxinEnvelope(d, rec) }
                .onSuccess {
                    // 11-20：邮筒写方留痕——备份恢复也是邮筒写方
                    fileLogger.info { "applyBackup(n=${JSONArray(rec).length()}) -> gengxin(信封) 单写（恢复主表）" }
                }
            val miyue = map.optString("miyue.txt")
            if (miyue.isNotEmpty()) runCatching { KeyListFile.saveCurrentRaw(tagRuleId, miyue) }
            Log.i(TAG, "applyBackup ${f.name}: $n files")
            n
        } catch (e: Exception) {
            Log.w(TAG, "applyBackup failed: ${e.message}")
            0
        }
    }

    /** 从 fullBackup.json 完整还原；动手前自动把当前现场留一份；返回恢复文件数（无备份=-1） */
    @Synchronized
    fun restoreAllFiles(tagRuleId: String): Int {
        val d = dir(tagRuleId)
        if (!d.exists() || !backupFile(tagRuleId).exists()) return -1
        // 覆盖式还原不可撤销 ⇒ 先把当前现场留一份（同名单份，只留最近一次）
        runCatching { writeBackup(tagRuleId, beforeRestoreFile(tagRuleId)) }
        return applyBackup(tagRuleId, backupFile(tagRuleId))
    }

    /** 是否存在「还原前现场」（界面据此决定要不要摆出撤销入口） */
    fun hasBeforeRestore(tagRuleId: String): Boolean = beforeRestoreFile(tagRuleId).exists()

    /**
     * 撤销上次还原：用还原前留的现场再还原一次；返回恢复文件数（无现场=-1）。
     * ⚠️ 这里**不再**留现场：再留会把现场本身写成"撤销前的状态"，现场就失去意义了。
     */
    @Synchronized
    fun restoreFromBefore(tagRuleId: String): Int = applyBackup(tagRuleId, beforeRestoreFile(tagRuleId))

    /**
     * 从文本导入书籍（照插件 restoreFromText）：`{bookName, characterData}` →
     * ①书名补进 liebiao.json（不在列表才追加末尾）②cunfang.txt=书名 ③characterRecords.json=数据
     * ④`shuming.<书名>.json`=数据 ⑤**gengxin.json=数据**。
     *
     * ⚠️ 旧版只写 3 个文件（cunfang/characterRecords/shuming）：
     * ①该书从未进 liebiao.json ⇒ 切走再回来，书从书架消失（当时 readBookList 只兜当前书）；
     * ②不写 gengxin.json ⇒ 朗读规则内存里仍是旧角色表，**下次朗读会把导入的数据覆盖回去，
     *   导入白做**（gengxin.json 正是"内存 ← 文件"的单向通道，见 rebind）。
     * 另：旧版这段还硬编码了绝对路径，没走 BASE_DIR。
     * 返回是否成功。
     */
    @Synchronized
    fun importBook(tagRuleId: String, bookName: String, characterData: String): Boolean {
        val n = bookName.trim()
        if (n.isEmpty()) return false
        val d = dir(tagRuleId)
        if (!d.exists() && !d.mkdirs()) return false
        return try {
            val json = JSONArray(characterData).toString(2)   // 顺带校验是数组
            val books = readBookList(tagRuleId).toMutableList()
            if (books.none { norm(it) == norm(n) }) {
                books.add(n)
                if (books.none { norm(it) == "默认" }) books.add("默认")
                saveBookList(tagRuleId, books)
            }
            currentBookFile(tagRuleId).writeText(n)
            File(d, "characterRecords.json").writeText(json)
            File(d, "shuming.$n.json").writeText(json)
            writeGengxinEnvelope(d, json)   // 章=cunfang 已切到新书 n，信封章=导入的这本书，正确
            Log.i(TAG, "importBook: $n (${JSONArray(json).length()} records)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "importBook failed: ${e.message}")
            false
        }
    }
}
