package com.github.jing332.tts

import com.github.jing332.database.entities.systts.AudioParams

typealias ValueProvider<T> = () -> T

data class SynthesizerConfig(
    // 【修改点】默认超时从 8000 改为 300000 (5分钟)
    // 确保全局单例在未被 UI 配置覆盖时，也有足够的配额让插件重试
    var requestTimeout: ValueProvider<Long> = { 300000 },
    var maxRetryTimes: ValueProvider<Int> = { 1 },
    var retryAppendText: ValueProvider<String> = { " " },
    var toggleTry: ValueProvider<Int> = { 1 },
    var retryDelay: ValueProvider<Long> = { 1000 },
    var streamPlayEnabled: ValueProvider<Boolean> = { true },
    var silenceSkipEnabled: ValueProvider<Boolean> = { false },
    var audioParams: ValueProvider<AudioParams> = { AudioParams(1f, 1f, 1f) },

    var bgmShuffleEnabled: ValueProvider<Boolean> = { false },
    var bgmEnabled: ValueProvider<Boolean> = { true },

    var provider: ValueProvider<Int> = { 0 },

    var restartOnMaxRetryMode: ValueProvider<Int> = { 0 },

    // 段间停顿毫秒数，0=关闭；合成器在两段之间插入等时长静音PCM（直写通道，不受变速/静音跳过影响）
    var segmentPauseMs: ValueProvider<Int> = { 0 },

    // ==================== 句尾固定静音（12-26 新增）====================
    // 按段尾标点分三档（毫秒，0=该档不固定）：句末 / 逗号类 / 无标点。
    // 由 SilenceRateRestoreAudioProcessor 把段尾静音截/补成固定墙钟时长。
    // 默认值必须与 SystemTtsConfig 的默认值一致。

    /** 句末（。！？…）固定句尾静音，默认 600ms */
    var tailFixedSentenceMs: ValueProvider<Int> = { 600 },

    /** 句中逗号类（，、；：—）固定句尾静音，默认 320ms */
    var tailFixedClauseMs: ValueProvider<Int> = { 320 },

    /** 无标点固定句尾静音，默认 260ms */
    var tailFixedNoPunctMs: ValueProvider<Int> = { 260 },

    // 预取并发数：同一请求内并发「请求/解码」的句子数，1=串行（与旧单发预取路径完全一致）。
    // 上限 8：过高可能触发服务端限流（mrwang 参考版同口径，他默认4）。
    // 默认 3，与设置层 SystemTtsConfig.prefetchConcurrency 的默认值保持一致——
    // 两层各拍一个数就会出现「设置页没动过、实际却按别的值跑」的错位（12-07 复核发现过同型问题）。
    // 注意收益边界：同插件请求在 TtsPluginEngineV2.mMutex 处串行执行 JS，
    // 整包型插件(豆包/千问 ByteArray)无加速但安全；HTTP 流式插件(Fish等)下载在锁外，真并行。
    var prefetchConcurrency: ValueProvider<Int> = { 3 },

    // 响度均衡目标响度（dBFS）：12-06 起由设置页给出，取代旧的 loudnessMaxGain 倍数口径。
    // 不在此处读取管理器内部常量，保持「设置层给值、算法层收敛」的单向依赖。
    var loudnessTargetDb: ValueProvider<Float> = { -17f },

    // ==================== 尾音检测（12-21 新增）====================
    // 合成音频末尾「戛然而止」（服务端截断）时打回重合成。判定放在
    // DefaultResultProcessor（原始解码 PCM，早于变速/去静音），算法见 AudioTailChecker。
    // 这几个 provider 的默认值与 SystemTtsConfig 的默认值**必须一致**，
    // 否则会出现「设置页没动过、引擎却按另一套值跑」的错位（12-07 复核踩过同型问题）。

    /** 尾音检测总开关。默认开启（12-21 用户令）：开启后非流式合成会先缓冲整段 PCM 再判尾音。 */
    var tailCheckEnabled: ValueProvider<Boolean> = { true },

    /**
     * 段级响度拉平（12-22 新增，12-23 改为双向全量）。默认开启。
     *
     * 补 [SpeakerLoudnessManager] 结构上补不了的那块：响度均衡是「按发音人一条固定增益」，
     * 对齐均值、对不齐同一发音人**句间方差**（实测豆包 磁性俊宇 同章 7 句极差 14 dB）。
     * 本开关控制成品出口处的段级补偿（算法见 [com.github.jing332.tts.loudness.SegmentLoudnessCompensator]）。
     *
     * 生效前提（由 `DefaultResultProcessor.segmentLoudnessAllowed` 统一门控，不是口头约定）：
     * 非流式合成、非 [com.github.jing332.database.entities.systts.source.LocalTtsSource]
     * （本地音效/本地 TTS 是固定素材，不动）、去标点后 ≥2 个有效字。
     * 流式模式下强行缓冲会把流式退化成整段合成（首句延迟回到整段时长），所以直接不生效、不报错。
     * 与 [tailCheckEnabled] **互相独立**：关掉尾音检测不连带关掉响度补偿，反之亦然。
     *
     * 暂无设置项 UI：App 层构造 [SynthesizerConfig] 时不传本字段，取默认 true。
     * 需要临时关闭时走这条 provider（测试/排障用），不要为此加一个用户看不见的开关。
     */
    var segmentLoudnessEnabled: ValueProvider<Boolean> = { true },

    /** 打回重合成的最多次数（0 = 只检测记录、不打回）。 */
    var tailCheckMaxRetry: ValueProvider<Int> = { 2 },

    /** 可听门限：高出底噪多少 dB 算「还能听见」。 */
    var tailCheckAudibleDb: ValueProvider<Double> = { 5.0 },

    /** 硬切判定阈值：末尾电平高出底噪多少 dB 判为戛然而止（同时决定规则1 的绝对阈值）。 */
    var tailCheckHardCutDb: ValueProvider<Double> = { 8.0 },

    /** 豁免时长：短于该毫秒数的音频不检测。 */
    var tailCheckMinDurationMs: ValueProvider<Int> = { 200 },
)
