package com.github.jing332.tts

import android.content.Context
import com.github.jing332.common.utils.StringUtils
import com.github.jing332.tts.error.TextProcessorError
import com.github.jing332.tts.synthesizer.ITextProcessor
import com.github.jing332.tts.synthesizer.TextSegment
import com.github.jing332.tts.synthesizer.TtsConfiguration
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

internal class TextProcessor(val context: SynthesizerContext) : ITextProcessor {
    private var configs: Map<Long, TtsConfiguration> = mapOf()
    override fun init(
        context: Context,
        configs: Map<Long, TtsConfiguration>
    ): Result<Unit, TextProcessorError> {
        this.configs = configs
        return Ok(Unit)
    }

    override fun process(
        text: String,
        forceConfigId: TtsConfiguration?,
        // 11-14：段落位置（见 ITextProcessor.process 注释）。默认实现不分级，
        // 原样挂到每个分句上，保持链路一致。
        paraIndex: Int,
        paraTotal: Int,
        bookName: String,
        // 12-14：跨章备货标记（见 ITextProcessor.process 注释）。lib 侧默认实现不分级，
        // 本参数不参与切句，仅为接口对齐——真正的消费点在 app 侧 TextProcessor
        // （它把 isPreload 传给规则引擎 handleText 第 3 参）。
        isPreload: Boolean,
    ): Result<List<TextSegment>, TextProcessorError> {
        val parts = StringUtils.splitSentences(text)
        // 12-10：本段切成了几笔、每笔是第几笔，**只在这里知道**，故在此打上 paraSeq。
        // 下游（AbstractMixSynthesizer 的并发批次/串行队列、重试与兜底递归）一律原样透传，
        // 不许按「list 下标」重算——批量提交多段时 list 下标是"批次位置"，不是"段内笔序"。
        return parts.mapIndexed { i, part ->
            TextSegment(
                text = part, tts = configs.values.random(),
                paraIndex = paraIndex, paraTotal = paraTotal,
                paraSeq = i + 1, paraSeqTotal = parts.size,
            )
        }.run { Ok(this) }
    }
}