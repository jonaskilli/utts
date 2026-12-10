package com.github.jing332.common

import android.graphics.Color
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data class LogEntry(
    val level: Int,
    val message: String,
    val time: String = "",
    val wrapLine: Boolean = true,
    val isPluginLog: Boolean = false,
    val isSpeechRuleLog: Boolean = false,
    // 渲染层级：0=主行；>0=从属于上一主行的子行(缩进显示)。用于“请求→获取结果”这类成对日志的分组表达
    val indent: Int = 0,
    // 请求发生时的配置项 id：日志快捷面板凭它定位配置项（0=无关联，如插件日志/系统日志）
    val configId: Long = 0,
    // 朗读规则实时分析出的角色名（用户 09-08）：仅多角色对话请求有值，供快捷面板精确改绑该角色
    val roleName: String = "",
    // 相同原因合并计数（10-11 用户令「相同原因的失败视为相同，日志可以×2、×3」）：
    // 相邻且原因指纹相同的失败/警告合并为一条，本字段记出现次数（1=未合并，不显示 ×N）。
    // 只作用于 ERROR/WARN；成功行、正文行不折叠
    val repeatCount: Int = 1,
    // 合并组的末条时间（与 time 同格式）：行头显示「首条–末条」完整时间用
    //（10-11 用户令：两头都要完整，不能只写秒钟）。repeatCount<=1 时为空串
    val endTime: String = "",
    // 书名 / 章标题（11-10 用户令「日志分小说，然后还要分章节」）：
    // 由朗读规则 v1.7 随片段透传，请求行经 MDC 落盘。空串=旧规则/单语音/定位失败，
    // 日志页按「无书章」处理（不画书条、不画章节签），与旧行为完全一致
    val bookName: String = "",
    val chapterTitle: String = "",
    // 11-13：请求实例 id（一次「请求音频」= 一个 id，其成功/失败/取消子行同 id）。
    // 落盘在该行的 message 前缀「⟨req:xxx⟩」里（见 SystemTtsService.logS/normalEvent）。
    // 用途：并发两笔请求交错完成时，日志页按 id 把子行挂回自己那张卡——
    // 此前只按出现顺序就近挂，实测「爷爷，」卡上挂着「他说，」的 0.9s/50.7KB，
    // 自己的成功行反而掉成孤立裸行。空串=旧日志行/无关联行，退回顺序配对。
    val reqId: String = "",
    // 11-14：段落位置（用户令「每个请求音频日志都标 1/5 这种段落标记」）。
    // U阅 每段一次请求，段号随请求进 Bundle → MDC 落盘 → 此处解析。
    // paraIndex 0-based；paraIndex<0 = 没带（旧格式行/子行占位），渲染不标。
    val paraIndex: Int = -1,
    val paraTotal: Int = 0,
    // 12-10（用户令「一段被切成三笔，段号都是 47/100 不合适，47 后要加序号」）：
    // 段内笔序（1-based），0 = 本段只有一笔或旧日志没带 → 渲染只标「47/100」。
    // 落盘在 logback 的 %X{paraSeq} 列（第 11 列，正文前一列），由 TextProcessor 分句时打上。
    val paraSeq: Int = 0,
    // 11-21：本笔是后台预加载（跨章备货/单段 preload_only）。落盘侧 MDC 带入，
    // 渲染层据此让预加载卡**不参与**吸顶「跟随滚动」与「正在朗读」匹配——
    // 卡本身照常显示（用户要看到正文），只是不让它把吸顶章名/朗读高亮带跑。
    // 旧格式行/子行无此段 → false，行为与改动前一致。
    val isPreload: Boolean = false,
) :
    Parcelable {
    fun getLevelChar(): String = level.toLogLevelChar()
}