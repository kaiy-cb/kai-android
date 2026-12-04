package com.mobileagent.execution

import java.io.ByteArrayOutputStream

/**
 * **纯逻辑 H264 码流解析**（不依赖 Android → JVM 单测可直接覆盖；2026-10-30 ROOT_MIRROR POC）。
 *
 * 背景：`screenrecord --output-format h264` 输出的是一条裸 H264 流；App 端要用 MediaCodec 硬解
 * 到聊天卡 SurfaceView。MediaCodec 对输入的要求是"一个访问单元（Access Unit）一个 buffer"，
 * 且必须带 Annex-B 起始码；而不同 ROM / screenrecord 版本可能输出两种封装：
 * - **Annex-B**：NAL 之间用 `00 00 00 01` 或 `00 00 01` 分隔（绝大多数情况）；
 * - **AVCC**：每个 NAL 前是 4 字节大端长度（没有起始码）。
 * 所以这里做一层解析：切 NAL → 按 VCL（切片）边界切访问单元 → 提取 SPS/PPS 作 codec-specific
 * data → 统一输出 Annex-B，供 [RootMirrorStream] 直接喂 MediaCodec。
 *
 * 关键实现细节：
 * - 起始码可能被一次 read 截断（前半截在上一个 chunk），所以**最后一段 NAL 永远等下一次数据**再产出，
 *   这样任何切分点都不会解析错（代价是首帧多等一个 NAL，对视频无感）；
 * - 4 字节起始码（`00 00 00 01`）前面那个 `00` 属于起始码，不能算进 NAL 载荷；
 * - 只有 SPS(7)/PPS(8)/IDR(5) 这些关键信息足够喂解码器；"关键帧缺失"由 [RootMirrorStream] 丢弃
 *   参数集之前的非关键帧；
 * - 数据异常（一直凑不出合法 NAL）时按上限丢弃重同步，**绝不无限增长内存、绝不抛异常**。
 *
 * 线程模型：**非线程安全**，只允许一个流读取线程使用（[RootMirrorStream] 保证）。
 */
class H264AccessUnitParser {

    /** 码流封装格式（自动探测）。 */
    enum class Format { UNKNOWN, ANNEX_B, AVCC }

    /** 一个 NAL 单元：type = H264 NAL 头低 5 位（7=SPS / 8=PPS / 5=IDR / 1=非关键帧切片）。 */
    data class NalUnit(val type: Int, val payload: ByteArray)

    /** 一个访问单元（MediaCodec 的一次输入）：一个 AU 通常 = SPS/PPS/SEI + 一个切片 NAL。 */
    data class AccessUnit(val nals: List<NalUnit>, val keyframe: Boolean) {
        /** 转成 MediaCodec 要求的 Annex-B 字节流（每个 NAL 前补 4 字节起始码）。 */
        fun toAnnexB(): ByteArray {
            var size = 0
            nals.forEach { size += 4 + it.payload.size }
            val out = ByteArray(size)
            var offset = 0
            nals.forEach { nal ->
                out[offset++] = 0
                out[offset++] = 0
                out[offset++] = 0
                out[offset++] = 1
                System.arraycopy(nal.payload, 0, out, offset, nal.payload.size)
                offset += nal.payload.size
            }
            return out
        }
    }

    companion object {
        const val NAL_SLICE = 1
        const val NAL_IDR = 5
        const val NAL_SEI = 6
        const val NAL_SPS = 7
        const val NAL_PPS = 8
        const val NAL_AUD = 9

        /** 单个 NAL 上限（4MB；正常 1080p 一帧远小于此），超过视为流错乱。 */
        private const val MAX_NAL_BYTES = 4 * 1024 * 1024

        /** 待解析缓冲上限（16MB）；超过直接清空重同步，避免异常流把内存吃光。 */
        private const val MAX_PENDING_BYTES = 16 * 1024 * 1024

        /** 单个 AU 最多 NAL 数（防恶意流把 AU 撑爆）。 */
        private const val MAX_NALS_PER_AU = 64

        /** 单次 feed 的最大解析循环次数（防死循环）。 */
        private const val MAX_ITERATIONS = 100_000

        private fun withStartCode(payload: ByteArray): ByteArray {
            val out = ByteArray(4 + payload.size)
            out[3] = 1
            System.arraycopy(payload, 0, out, 4, payload.size)
            return out
        }

        private fun isVcl(type: Int): Boolean = type in 1..5

        private fun isPrefixNal(type: Int): Boolean =
            type == NAL_SEI || type == NAL_SPS || type == NAL_PPS || type == NAL_AUD || type in 14..18
    }

    private val pending = ByteArrayOutputStream(64 * 1024)
    private val auNals = ArrayList<NalUnit>(8)

    /** 已探测到的封装格式。 */
    var format: Format = Format.UNKNOWN
        private set

    /** 流里出现过的 SPS / PPS（Annex-B，含 4 字节起始码；MediaCodec 的 csd-0 / csd-1）。 */
    @Volatile
    var sps: ByteArray? = null
        private set

    @Volatile
    var pps: ByteArray? = null
        private set

    /** codec-specific data：SPS + PPS 都到齐才非 null。 */
    val codecSpecificData: Pair<ByteArray, ByteArray>?
        get() {
            val s = sps ?: return null
            val p = pps ?: return null
            return s to p
        }

    /** 清空全部状态（流重连/换屏时用）。 */
    fun reset() {
        pending.reset()
        auNals.clear()
        format = Format.UNKNOWN
        sps = null
        pps = null
    }

    /**
     * 喂一段原始字节，返回**已经解析完整**的访问单元（可能 0 个；最后一段 NAL 会留到下次）。
     * 任何输入都不抛异常。
     */
    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size): List<AccessUnit> {
        if (length <= 0 || offset < 0 || offset + length > data.size) return emptyList()
        if (pending.size() + length > MAX_PENDING_BYTES) {
            // 明显不是可解析的 H264（或解析一直凑不出 NAL）：清空重同步，绝不无限涨内存。
            reset()
            return emptyList()
        }
        pending.write(data, offset, length)
        var source = pending.toByteArray()
        pending.reset()
        val out = ArrayList<AccessUnit>()
        var iterations = 0
        while (source.isNotEmpty() && iterations++ < MAX_ITERATIONS) {
            if (format == Format.UNKNOWN) {
                val dropped = try {
                    detect(source)
                } catch (_: Throwable) {
                    source.size
                }
                if (dropped > 0) {
                    // 丢掉垃圾/前缀，继续（detect 可能同时把 format 定下来）
                    source = source.copyOfRange(dropped.coerceAtMost(source.size), source.size)
                    continue
                }
                if (format == Format.UNKNOWN) break // 数据还不够判断格式：等下一次 feed
                continue // 格式已确定：下一轮开始真正解析
            }
            val consumed = try {
                if (format == Format.ANNEX_B) {
                    parseAnnexBInto(source, out)
                } else {
                    parseAvccInto(source, out)
                }
            } catch (_: Throwable) {
                1 // 任何异常都按"丢 1 字节重同步"处理，绝不把异常抛给调用方
            }
            if (consumed <= 0) break
            source = source.copyOfRange(consumed.coerceAtMost(source.size), source.size)
        }
        if (source.isNotEmpty()) pending.write(source)
        return out
    }

    /** 流结束时把最后一个攒着的 AU 吐出来（正常直播用不到；测试/收尾用）。 */
    fun flush(): List<AccessUnit> {
        val out = ArrayList<AccessUnit>()
        if (auNals.isNotEmpty()) {
            out += buildAccessUnit()
            auNals.clear()
        }
        pending.reset()
        return out
    }

    // ────────────────────────────────────────────────────────────────────────
    // 格式探测 / 解析
    // ────────────────────────────────────────────────────────────────────────

    /** 返回消耗的字节数（0 = 等更多数据）。 */
    private fun detect(source: ByteArray): Int {
        if (source.size < 4) return 0
        if (startCodeLength(source, 0) > 0) {
            format = Format.ANNEX_B
            return 0
        }
        val startCode = indexOfStartCode(source, 0)
        if (startCode > 0) {
            // 前面是垃圾（或流从半截开始）：丢掉，从第一个起始码重新开始
            format = Format.ANNEX_B
            return startCode
        }
        if (source.size < 5) return 0
        val len = readInt(source, 0)
        if (len in 1..MAX_NAL_BYTES) {
            format = Format.AVCC
            return 0
        }
        // 既不是起始码也不是合法 AVCC 长度：丢 1 字节继续找（上限由 MAX_PENDING_BYTES 兜底）
        return 1
    }

    private fun parseAnnexBInto(source: ByteArray, out: MutableList<AccessUnit>): Int {
        if (startCodeLength(source, 0) == 0) return 1
        var cursor = 0
        while (true) {
            val scLen = startCodeLength(source, cursor)
            if (scLen == 0) return cursor
            val bodyStart = cursor + scLen
            val next = indexOfStartCode(source, bodyStart)
            if (next <= bodyStart) return cursor // 最后一个 NAL 还没结束：留着等下次
            emitNal(source.copyOfRange(bodyStart, next), out)
            cursor = next
        }
    }

    private fun parseAvccInto(source: ByteArray, out: MutableList<AccessUnit>): Int {
        if (source.size < 4) return 0
        val len = readInt(source, 0)
        if (len <= 0 || len > MAX_NAL_BYTES) {
            // 中途出现不合法的长度：退回自动探测（可能是错帧/垃圾数据）
            format = Format.UNKNOWN
            return 1
        }
        if (source.size < 4 + len) return 0 // 等更多数据
        emitNal(source.copyOfRange(4, 4 + len), out)
        return 4 + len
    }

    private fun emitNal(payload: ByteArray, out: MutableList<AccessUnit>) {
        if (payload.isEmpty()) return
        val type = payload[0].toInt() and 0x1F
        when (type) {
            NAL_SPS -> sps = withStartCode(payload)
            NAL_PPS -> pps = withStartCode(payload)
        }
        val nal = NalUnit(type, payload)
        if (auNals.isNotEmpty() && startsNewAccessUnit(type)) {
            out += buildAccessUnit()
            auNals.clear()
        }
        auNals += nal
        if (auNals.size >= MAX_NALS_PER_AU) {
            out += buildAccessUnit()
            auNals.clear()
        }
    }

    /** 访问单元边界：当前 AU 已经含切片时，再遇到"切片或参数集/分隔符"就是下一个 AU。 */
    private fun startsNewAccessUnit(type: Int): Boolean {
        val hasVcl = auNals.any { isVcl(it.type) }
        if (!hasVcl) return false
        return isVcl(type) || isPrefixNal(type)
    }

    private fun buildAccessUnit(): AccessUnit {
        val nals = ArrayList(auNals)
        return AccessUnit(nals = nals, keyframe = nals.any { it.type == NAL_IDR })
    }

    // ────────────────────────────────────────────────────────────────────────
    // 字节工具
    // ────────────────────────────────────────────────────────────────────────

    /** 在 [index] 处的起始码长度：4 = `00 00 00 01`，3 = `00 00 01`，0 = 不是起始码。 */
    private fun startCodeLength(bytes: ByteArray, index: Int): Int {
        if (index < 0 || index + 3 > bytes.size) return 0
        if (bytes[index].toInt() != 0 || bytes[index + 1].toInt() != 0) return 0
        if (bytes[index + 2].toInt() == 1) return 3
        if (index + 4 <= bytes.size && bytes[index + 2].toInt() == 0 && bytes[index + 3].toInt() == 1) return 4
        return 0
    }

    /**
     * 从 [from] 起找下一个起始码，返回**起始码的第一个字节下标**。
     * 4 字节起始码（`00 00 00 01`）时返回的是前面那个 `00` 的下标（它属于起始码，不属于上一个 NAL）。
     */
    private fun indexOfStartCode(bytes: ByteArray, from: Int): Int {
        var i = from.coerceAtLeast(0)
        while (i + 2 < bytes.size) {
            if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 && bytes[i + 2].toInt() == 1) {
                return if (i > 0 && bytes[i - 1].toInt() == 0) i - 1 else i
            }
            i++
        }
        return -1
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int {
        if (offset + 4 > bytes.size) return -1
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }
}
