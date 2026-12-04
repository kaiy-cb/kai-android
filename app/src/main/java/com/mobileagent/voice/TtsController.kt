package com.mobileagent.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 回答朗读（系统 TTS，2026-11-11）。
 *
 * 为什么用系统 TTS 而不是内置模型：系统 TTS 不增加包体、不用下载模型、各家手机都有；
 * 需要更好音色时用户可以在系统设置里换引擎。缺点是音色因机型而异——对"边看设备边听结论"
 * 这个用法足够。
 *
 * 关键行为：
 * - 懒初始化：只有第一次朗读才创建引擎（不拖慢冷启动）；
 * - 长文本分段：Markdown 清理后按句切段，逐段入队，避免被引擎截断；
 * - 中文优先：设备没有中文语音包时回退系统默认（并在 [available] 上暴露失败）。
 */
@Singleton
class TtsController @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    /** 引擎是否可用（初始化失败/设备没有 TTS 引擎 → false，UI 不显示朗读按钮）。 */
    private val _available = MutableStateFlow(true)
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private var tts: TextToSpeech? = null
    private var initialized = false
    private var initFailed = false
    private var pendingText: String? = null
    private var speechRate = 1.0f

    /** 当前这次朗读的最后一个 utteranceId；只有它播完才把 speaking 置 false。 */
    private var lastUtteranceId: String? = null

    fun setRate(rate: Float) {
        speechRate = rate.coerceIn(0.5f, 2.0f)
        runCatching { tts?.setSpeechRate(speechRate) }
    }

    /** 朗读一段 Markdown（内部会清理 + 分段）。已在朗读时先停掉旧的。 */
    /**
     * 主动检查设备有没有 TTS 引擎（不创建引擎，开销很小）。
     *
     * 为什么需要：`TextToSpeech` 初始化失败只会给一句 status=-1，UI 拿不到原因。
     * Android 11+ 如果 AndroidManifest 没声明 `TTS_SERVICE` 的 `<queries>`，
     * getEngines 会返回空——这种情况要在显示按钮之前就判断出来，而不是让用户点了才发现。
     */
    fun refreshAvailability() {
        _available.value = engineCount(context) > 0
    }

    fun speak(markdown: String) {
        val chunks = SpeechText.prepare(markdown)
        if (chunks.isEmpty()) return
        ensureEngine()
        if (initFailed) {
            _available.value = false
            return
        }
        if (!initialized) {
            // 引擎还在初始化：记住这次请求，init 回调里再播
            pendingText = markdown
            return
        }
        enqueue(chunks)
    }

    fun stop() {
        pendingText = null
        lastUtteranceId = null
        runCatching { tts?.stop() }
        _speaking.value = false
    }

    // ---------------------------------------------------------------- 内部

    private fun ensureEngine() {
        if (tts != null || initFailed) return
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                initialized = true
                runCatching {
                    val engine = tts
                    val zh = engine?.setLanguage(Locale.SIMPLIFIED_CHINESE)
                    if (zh == TextToSpeech.LANG_MISSING_DATA || zh == TextToSpeech.LANG_NOT_SUPPORTED) {
                        // 没有中文语音包：保留系统默认语言，总比不出声好
                        Log.w(TAG, "设备缺少中文语音包，使用系统默认语音")
                        engine?.setLanguage(Locale.getDefault())
                    }
                    engine?.setSpeechRate(speechRate)
                    engine?.setOnUtteranceProgressListener(progressListener)
                }
                pendingText?.let { text ->
                    pendingText = null
                    val chunks = SpeechText.prepare(text)
                    if (chunks.isNotEmpty()) enqueue(chunks)
                }
            } else {
                initFailed = true
                _available.value = false
                Log.w(TAG, "TTS 初始化失败（status=$status）")
            }
        }
    }

    private fun enqueue(chunks: List<String>) {
        val engine = tts ?: return
        runCatching { engine.stop() }
        _speaking.value = true
        chunks.forEachIndexed { index, chunk ->
            val id = "kai-tts-" + UUID.randomUUID().toString().take(8) + "-$index"
            if (index == chunks.lastIndex) lastUtteranceId = id
            engine.speak(chunk, if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, id)
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            if (utteranceId != null && utteranceId == lastUtteranceId) {
                _speaking.value = false
                lastUtteranceId = null
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            _speaking.value = false
            lastUtteranceId = null
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            Log.w(TAG, "TTS 播报失败 errorCode=$errorCode")
            _speaking.value = false
            lastUtteranceId = null
        }
    }

    companion object {
        private const val TAG = "KAI_TTS"

        /**
         * 设备上有几个 TTS 引擎。
         *
         * 用 PackageManager 查 `INTENT_ACTION_TTS_SERVICE`，而不是 `TextToSpeech.getEngines()`：
         * 后者需要先创建引擎实例（创建失败就没法查），查询本身也会因为包可见性返回空。
         * 前提是 AndroidManifest 里声明了 `<queries><intent action=TTS_SERVICE/></queries>`。
         */
        fun engineCount(context: Context): Int = runCatching {
            context.packageManager.queryIntentServices(
                android.content.Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
                0,
            ).size
        }.getOrDefault(0)
    }
}
