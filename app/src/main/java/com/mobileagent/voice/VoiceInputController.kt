package com.mobileagent.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechStreamService

/**
 * 内置离线语音识别（Vosk，中文小模型），DeepSeek 桌面端式交互：
 * 点语音按钮开始录音 → 输入框变成实时波形（振幅随声音变化）→ 再点一次停止 →
 * 识别结果写回输入框。
 *
 * 录音链路：自己持有 AudioRecord（16k 单声道 PCM16），每个缓冲计算 RMS 振幅
 * 推给 [amplitude] 供波形动画使用，同时把 PCM 写入管道喂给 Vosk 的
 * SpeechStreamService 识别——单一录音源，波形与识别共用。
 *
 * 模型管理：首次使用下载 ~42MB 离线模型（从 KAI 自己的服务器下载，sha256 校验；
 * 服务器不可用时回退官方源），之后全程离线。
 */
@Singleton
class VoiceInputController @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    sealed interface State {
        data object Idle : State

        /** 正在聆听；partial 为当前这句话的中间结果 */
        data class Listening(val partial: String) : State

        /** 正在下载识别模型 */
        data class Downloading(val downloadedMb: Int, val totalMb: Int) : State

        /** 模型不存在（等待用户触发下载） */
        data object NeedsModel : State

        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** 实时录音振幅（0..1，已平滑），驱动输入框里的波形动画 */
    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude

    /** 一句话的最终结果（seq 用于 UI 去重），仍在聆听中，UI 追加文本即可 */
    private val _finalText = MutableStateFlow<Pair<Int, String>?>(null)
    val finalText: StateFlow<Pair<Int, String>?> = _finalText

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val finalSeq = AtomicInteger(0)

    @Volatile
    private var recording = false

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var streamService: SpeechStreamService? = null
    private var audioRecord: AudioRecord? = null

    /** 模型目录（解压后形如 files/vosk-model-small-cn-0.22） */
    private fun modelDir(): File? =
        com.mobileagent.util.SafeFiles.listFiles(context.filesDir)?.firstOrNull { it.isDirectory && it.name.startsWith("vosk-model") }

    fun hasModel(): Boolean = modelDir()?.let { dir -> com.mobileagent.util.SafeFiles.listFiles(dir)?.isNotEmpty() == true } == true

    fun start() {
        when (_state.value) {
            is State.Listening -> return
            is State.Downloading -> return
            else -> Unit
        }
        if (!hasModel()) {
            _state.value = State.NeedsModel
            return
        }
        scope.launch { beginListening() }
    }

    fun stop() {
        // 顺序很重要：先停录音循环（其 finally 会 close 管道 → vosk 读到 EOF，
        // 处理完剩余音频并回调最终结果后自然退出），稍后再兜底停服务/释放资源。
        // 若先杀 vosk 读线程，录音线程还在写管道会抛 "Read end dead"。
        recording = false
        val rec = recognizer
        recognizer = null
        val service = streamService
        streamService = null
        val record = audioRecord
        audioRecord = null
        scope.launch {
            delay(600)
            runCatching { service?.stop() }
            runCatching { rec?.close() }
            runCatching { record?.release() }
        }
        if (_state.value is State.Listening || _state.value is State.Failed) {
            _state.value = State.Idle
        }
        _amplitude.value = 0f
    }

    fun downloadModel() {
        if (_state.value is State.Downloading) return
        scope.launch {
            _state.value = State.Downloading(0, 42)
            var lastError: Throwable? = null
            // 优先 KAI 自己的服务器（国内快）；失败再回退官方源，两个源都是同一份 sha256
            for (url in MODEL_URLS) {
                try {
                    // 与 API 请求同一套 URL 安全校验：仅 http(s) 且拒绝环回/私有/保留地址
                    com.mobileagent.util.UrlGuard.validateOrThrow(url, allowPrivate = false)
                    downloadAndUnzip(url)
                    _state.value = State.Idle
                    start()
                    return@launch
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            _state.value = State.Failed(
                "模型下载失败：${lastError?.message ?: lastError?.javaClass?.simpleName ?: "未知错误"}",
            )
        }
    }

    // ------------------------------------------------------------ 录音与识别

    private suspend fun beginListening() {
        withContext(Dispatchers.IO) {
            try {
                val dir = modelDir() ?: throw IllegalStateException("模型目录不存在")
                val m = model ?: Model(dir.absolutePath).also { model = it }
                val rec = Recognizer(m, SAMPLE_RATE)
                recognizer = rec

                // 管道：录音线程写 PCM，vosk 线程读
                val pis = PipedInputStream(PIPE_BUFFER)
                val pos = PipedOutputStream(pis)

                val service = SpeechStreamService(rec, pis, SAMPLE_RATE)
                streamService = service
                _state.value = State.Listening("")
                _amplitude.value = 0f
                service.start(listener)

                recordLoop(pos)
            } catch (t: Throwable) {
                _state.value = State.Failed("语音识别启动失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** 录音主循环：读 PCM → 算振幅 → 写管道；[recording] 置 false 或异常时退出。 */
    private fun recordLoop(pos: PipedOutputStream) {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE.toInt(),
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) throw IllegalStateException("无法初始化录音缓冲")
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE.toInt(),
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, 4096) * 2,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("麦克风不可用（检查 RECORD_AUDIO 权限或是否被其他应用占用）")
        }
        audioRecord = record
        record.startRecording()
        val buf = ByteArray(2048)
        recording = true
        try {
            while (recording) {
                val n = record.read(buf, 0, buf.size)
                if (n <= 0) break
                try {
                    pos.write(buf, 0, n)
                    pos.flush()
                } catch (e: java.io.IOException) {
                    // 读端（vosk 线程）已结束 = 停止流程的一部分，静默退出而不是报错
                    break
                }
                _amplitude.value = rmsOf(buf, n)
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            if (audioRecord === record) audioRecord = null
            runCatching { pos.close() } // EOF 让 vosk 处理完剩余音频并给出最终结果
        }
    }

    private fun rmsOf(buf: ByteArray, n: Int): Float {
        if (n < 2) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < n) {
            val sample = (((buf[i].toInt() and 0xFF)) or (buf[i + 1].toInt() shl 8)).toShort().toInt()
            sum += (sample * sample).toDouble()
            i += 2
        }
        val rms = sqrt(sum / (n / 2)) / 32768.0
        // 增益 + EMA 平滑：安静时接近 0，正常说话在 0.2~0.8
        val normalized = (rms * 6.0).coerceIn(0.0, 1.0).toFloat()
        return _amplitude.value * 0.55f + normalized * 0.45f
    }

    private val listener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String?) {
            val partial = parseTextField(hypothesis, "partial") ?: return
            if (_state.value is State.Listening) {
                _state.value = State.Listening(partial)
            }
        }

        override fun onResult(hypothesis: String?) {
            emitFinal(hypothesis)
        }

        override fun onFinalResult(hypothesis: String?) {
            emitFinal(hypothesis)
        }

        override fun onError(exception: Exception?) {
            // 用户点停止后，vosk 线程被中断会迟到此回调——这不是真错误，忽略，
            // 否则会误弹「语音识别不可用 / 重新下载模型」对话框
            if (_state.value !is State.Listening) return
            _state.value = State.Failed("识别出错：${exception?.message ?: "未知错误"}")
        }

        override fun onTimeout() {
            if (_state.value !is State.Listening) return
            _state.value = State.Idle
        }
    }

    /**
     * 仅调试：注入一段"已识别"文本，走和 Vosk 结果**完全相同的下游链路**
     * （finalText → ChatViewModel 去重/投递 → 输入框或连续语音自动发送）。
     *
     * 为什么需要它：真机验证连续语音时，靠"对着麦克风喊"不可复现（环境噪音、模型没装、
     * 识别波动都会让结论不可信）。这个入口只替换"识别结果"这一步，后面的链路是真的。
     * release 包直接返回，不产生任何行为。
     */
    fun injectRecognizedForTest(text: String) {
        if (!com.mobileagent.BuildConfig.DEBUG) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        _finalText.value = finalSeq.incrementAndGet() to clean
    }

    private fun emitFinal(hypothesis: String?) {
        val text = parseTextField(hypothesis, "text")?.let { stripSpaces(it) } ?: return
        if (text.isBlank()) return
        _finalText.value = finalSeq.incrementAndGet() to text
        if (_state.value is State.Listening) {
            _state.value = State.Listening("")
        }
    }

    /**
     * Vosk 中文模型输出自带分词空格（如「在 吗 在 吗」）。
     * 去掉汉字/中文标点之间的空格；英文单词、数字之间的空格保留，避免粘连。
     */
    private fun stripSpaces(text: String): String = text.replace(
        Regex("(?<=[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef，。？！、；：…—]) +(?=[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])"),
        "",
    )

    private fun parseTextField(json: String?, field: String): String? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(json)
            (root as? kotlinx.serialization.json.JsonObject)?.get(field)?.let {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content
            }
        }.getOrNull()
    }

    private suspend fun downloadAndUnzip(url: String) {
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val request = okhttp3.Request.Builder().url(url).build()
        val zipFile = File(context.cacheDir, "vosk-model.zip")
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("响应体为空")
            val total = body.contentLength()
            var downloaded = 0L
            body.byteStream().use { input ->
                zipFile.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val totalMb = (total / (1024 * 1024)).toInt().takeIf { it > 0 } ?: 42
                        val mb = (downloaded / (1024 * 1024)).toInt()
                        val last = (_state.value as? State.Downloading)
                        if (last == null || last.downloadedMb != mb) {
                            _state.value = State.Downloading(mb, totalMb)
                        }
                    }
                }
            }
        }
        verifySha256(zipFile, MODEL_SHA256)
        unzipIntoFilesDir()
    }

    /** 校验下载的模型 zip：宁可报错，也不解压被篡改/损坏的模型。 */
    private fun verifySha256(file: java.io.File, expected: String) {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expected, ignoreCase = true)) {
            file.delete()
            throw IllegalStateException("模型校验失败（文件损坏或被篡改），请重试")
        }
    }

    private fun unzipIntoFilesDir() {
        val zipFile = File(context.cacheDir, "vosk-model.zip")
        java.util.zip.ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            val filesRoot = context.filesDir
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = File(filesRoot, entry.name).canonicalFile
                // 防 zip 路径穿越
                if (!target.path.startsWith(filesRoot.canonicalFile.path)) {
                    throw IllegalStateException("非法压缩条目：${entry.name}")
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    target.outputStream().use { zip.copyTo(it) }
                }
                zip.closeEntry()
            }
        }
        zipFile.delete()
    }

    companion object {
        private const val SAMPLE_RATE = 16000f
        private const val PIPE_BUFFER = 64 * 1024

        /** Vosk 官方中文小模型（~42MB，解压后 ~90MB，离线运行）。 */
        const val MODEL_NAME_HINT = "vosk-model-small-cn-0.22"

        /**
         * Vosk 官方中文小模型（~42MB，解压后 ~90MB，离线运行）。
         * 开源版只使用官方源；国内网络慢的话可由使用者自行替换为可达镜像。
         */
        const val DEFAULT_MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip"

        private val MODEL_URLS = listOf(DEFAULT_MODEL_URL)

        /** zip 的 SHA-256：下载后必须校验一致才解压。 */
        const val MODEL_SHA256 = "3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba"
    }
}
