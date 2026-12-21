package com.github.jing332.tts_server_android.service.systts.help

import com.github.jing332.database.entities.systts.GroupWithSystemTts

/**
 * 配置表（分组 + 配置项）的**进程内快照**（12-21 角色管理页加载提速）。
 *
 * ## 为什么需要
 *
 * `dbm.systemTtsV2.getAllGroupWithTts()` 是 `@Transaction` 的全表查询：组表 + 全部配置项，
 * 每条配置的 `config` 列都要走 TypeConverter 做一次 kotlinx 反序列化。本机现状 1800+ 条启用配置，
 * 一次查询的成本落在几百毫秒量级（**主线程**上做就是肉眼可见的「从零到有的加载」）。
 *
 * 角色管理页每次进入都要这份表来算「启用签名」，原先靠组合期同步查询预取；
 * 但同一份数据页面里还有别的消费者（规则重生成要按 order 展平、列表页要建 name/anchor 映射），
 * 各自再查一遍等于把整表反序列化重复数次。
 *
 * ## 语义边界
 *
 * 这只是**上一次 Room Flow 送来的列表**的引用，不是第二份真相：
 * 每次 Flow 发射都会整表覆盖写入，页面订阅的仍是 Flow（权威源）。
 * 进程重启后为空 → 首帧仍走一次 Flow 异步查询（不阻塞主线程），之后每次进页面都是即时有数据。
 *
 * ⚠️ 不要在这里做任何过滤/加工：这里存的就是原样快照，口径由各调用点自己决定。
 */
object SystemTtsGroupsCache {
    @Volatile
    var groups: List<GroupWithSystemTts>? = null
        private set

    /** 由 Room Flow 的每次发射覆盖（调用方只在列表非空时写，避免空表把可用快照清掉）。 */
    fun put(value: List<GroupWithSystemTts>) {
        groups = value
    }
}
