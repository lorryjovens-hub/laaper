package com.wangzan101.mika.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * 朗读（TTS）封装（Laaper 新增）。
 *
 * 上游 Mika 只有「听」没有「说」：`SystemSpeech` 和 `DoubaoSpeech` 都是识别，
 * 全项目没有一处 TextToSpeech。语音对话缺了一半。
 *
 * 这里刻意**先用系统 TTS 而不是云端合成**，三个理由：
 *
 * 1. **零配置**。用户装完就能用，不用先填一个 API key 才能听到声音。
 * 2. **离线可用**。地铁里、飞行模式下也能念——而「听回复」恰恰是这些场景最需要。
 * 3. **不花钱**。云端 TTS 按字符计费，自动朗读每条回复会持续产生成本。
 *
 * 云端音质更好，留成可选升级（设置里换 provider），不在第一版强加。
 *
 * 一个必须处理的现实：**有的手机没有 TTS 引擎**（精简 ROM 常见）。
 * 所以 [ready] 是状态而不是布尔常量，界面要按它决定显不显示朗读按钮——
 * 显示一个点了没反应的喇叭，比没有喇叭更糟。
 */
class Tts(context: Context) {

    private val _ready = MutableStateFlow(false)
    /** 引擎是否可用。false 时界面不该给朗读入口。 */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _speaking = MutableStateFlow(false)
    /** 正在念。用于按钮在「朗读」与「停止」之间切换。 */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private var engine: TextToSpeech? = null
    private var pendingLanguage: String? = null

    init {
        engine = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val e = engine
                if (e != null) {
                    // 进度回调：不设它，speaking 会永远停在 true，按钮再也回不到「朗读」
                    e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) { _speaking.value = true }
                        override fun onDone(utteranceId: String?) { _speaking.value = false }
                        @Deprecated("旧接口，但仍被部分引擎调用")
                        override fun onError(utteranceId: String?) { _speaking.value = false }
                        override fun onError(utteranceId: String?, errorCode: Int) { _speaking.value = false }
                    })
                    pendingLanguage?.let { applyLanguage(it) }
                    applyLanguage(null)
                    _ready.value = true
                }
            }
        }
    }

    /**
     * 念一段话。
     *
     * 长文本要截断：系统 TTS 对超长文本的处理各厂商不一致，有的直接静音。
     * 语音场景本来就该短——一句回答念三分钟没人听得下去。
     */
    fun speak(text: String, flush: Boolean = true) {
        if (!_ready.value) return
        val clean = clean(text)
        if (clean.isBlank()) return
        val cut = if (clean.length > MAX_CHARS) clean.take(MAX_CHARS) + "…" else clean
        engine?.speak(cut, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "laaper-${System.nanoTime()}")
    }

    fun stop() {
        engine?.stop()
        _speaking.value = false
    }

    /** 切换朗读语言。识别和朗读要一致，否则中文回答会用英文音素念出来。 */
    fun setLanguage(tag: String?) {
        pendingLanguage = tag
        if (_ready.value) applyLanguage(tag)
    }

    fun release() {
        runCatching { engine?.stop() }
        runCatching { engine?.shutdown() }
        engine = null
        _ready.value = false
        _speaking.value = false
    }

    private fun applyLanguage(tag: String?) {
        val e = engine ?: return
        val locale = if (tag.isNullOrBlank()) Locale.getDefault() else Locale.forLanguageTag(tag)
        val r = runCatching { e.setLanguage(locale) }.getOrNull()
        // 语言不支持时退回系统默认——比不出声好
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            runCatching { e.setLanguage(Locale.getDefault()) }
        }
    }

    companion object {
        /** 念出来的上限。超出部分用省略号收尾，不做静默截断。 */
        const val MAX_CHARS = 600

        /**
         * 去掉不该被念出来的东西：Markdown 标记、代码块、URL、多余空白。
         *
         * 不做这一步的话，TTS 会认真地把「三个反引号 kotlin」念出来，
         * 用户第一反应是「这东西坏了」。
         */
        fun clean(text: String): String = text
            .replace(Regex("```[\\s\\S]*?```"), "（代码略）")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), "")
            .replace(Regex("\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
            .replace(Regex("https?://\\S+"), "（链接）")
            .replace(Regex("[#*_>]{1,}"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
