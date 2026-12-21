package com.github.jing332.tts

import com.github.jing332.database.entities.systts.SystemTtsV2
import com.github.jing332.database.entities.systts.source.TextToSpeechSource

/**
 * 试听链路（[TaggedTtsPreviewPlayer]）的出音结果出口。
 *
 * lib-tts 不能依赖 app 层的失效音色清理器，这里只暴露原始事实（配置项、音源、异常、
 * 本次试听会话 id），由 app 启动时注册监听转发给清理器。未注册时为空操作。
 */
object PreviewAudioEvents {
    @Volatile
    var onSuccess: ((SystemTtsV2, TextToSpeechSource) -> Unit)? = null

    @Volatile
    var onFailure: ((SystemTtsV2, TextToSpeechSource, Throwable, String) -> Unit)? = null
}
