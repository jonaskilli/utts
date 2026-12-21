package com.github.jing332.database.entities.systts

import android.os.Parcelable
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.github.jing332.database.constants.SpeechTarget
import com.github.jing332.database.entities.MapConverters
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Parcelize
@Serializable
@TypeConverters(MapConverters::class)
data class SpeechRuleInfo(
    var target: Int = SpeechTarget.ALL,

    var isStandby: Boolean = false,
    // 上游遗留，全仓无任何读写点（备用查找只按 tagName + tagRuleId 认亲）。
    // 保留而非删除：它对应 DB 列 speechRule_specifiedStandbyId，删字段必须同步升版本 +
    // 写 34→35 迁移，而 AutoMigration(DeleteColumn) 需要源码侧的 34.json（仓内 schemas 只到 31）。
    // 备份/导入 JSON 里也不会出现它（恒为 null 不参与序列化），留着零成本。
    var specifiedStandbyId: Long? = null,

    var tag: String = "",

    // ⚠️ 原 tagRuleId 字段已于 11-11 整体删除（用户令「数据库里真的不存，字段整个删掉」）：
    // 本机朗读规则只有一套，归属是常量，存在配置里纯属冗余，还让导出 JSON 多出一项、
    // 与 z阅读 的配置列表对不上。需要规则 id 的地方一律用 SpeechRuleIds.RULE_ID。

    // 显示在列表右上角的标签名
    var tagName: String = "",

    // 用于存储tag的数据
    // 例: key=role, value=张三
    var tagData: Map<String, String> = mutableMapOf(),

    // 用于标识tts配置的唯一性，由脚本处理后将 tag 与 id 返回给程序以找到朗读
    var configId: Long = 0L,

    // 方案B：底层英文 voice（TTS 引擎真实发音人标识，如 zh-CN-XiaoxiaoNeural）
    // 运行时由 app 从 SystemTtsV2.ttsConfig.source.voice 填充，不进 DB 序列化
    @Transient
    @androidx.room.Ignore
    var voice: String = "",

    // 方案B：发音人显示名（如"晓晓"），运行时由 app 从 SystemTtsV2.displayName 填充
    @Transient
    @androidx.room.Ignore
    var displayName: String = "",
) : Parcelable {
    // 12-21 复核：原来的 `val mutableTagData get() = tagData as MutableMap` 强转视图已删——
    // 全仓零调用，留着只会招来「就地 clear() 把别人 Map 改脏」这类事故（本仓真发生过）。

    /**
     * 判断tag是否相同
     * @return 相同
     */
    /** 标签是否相同。11-11 起规则归属是常量，不再参与比较。 */
    fun isTagSame(rule: SpeechRuleInfo): Boolean = tag == rule.tag

    fun resetTag() {
        tag = ""
        tagName = ""
        // 12-21 复核修复：原来是 mutableTagData.clear()，而 mutableTagData 是
        // `tagData as MutableMap` 的强转视图——`.copy()` 出来的浅拷贝与原对象共享同一个
        // Map 实例，clear() 会连坐原实体（甚至同一份 config JSON 解码出的其它行）。
        // 改成重新绑定一个空 Map：只动自己的引用，绝不触碰别人的数据。
        tagData = emptyMap()
    }

    fun isTagDataEmpty(): Boolean = tagData.filterValues { it.isNotEmpty() }.isEmpty()

}