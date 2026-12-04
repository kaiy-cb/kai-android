package com.mobileagent.execution

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ROOT_MIRROR 的 H264 解析纯逻辑测试（JVM，不碰 Android / MediaCodec）。
 *
 * 锁住三件事（真机 screenrecord 两种封装都可能出现）：
 * 1) Annex-B（3/4 字节起始码、任意 chunk 切分）与 AVCC（4 字节长度前缀）都能切出正确 NAL；
 * 2) 访问单元按 VCL 边界切分，关键帧标记跟随 IDR；
 * 3) SPS/PPS 提取成 MediaCodec 需要的 csd，且统一输出 Annex-B；垃圾数据不崩不挂。
 */
class H264AccessUnitParserTest {

    // ── 构造测试数据的小工具 ──────────────────────────────────────────────

    /** 一个 NAL：header 低 5 位是 type；payload 只用 ASCII，避免意外出现 00 00 01。 */
    private fun nal(type: Int, payload: String): ByteArray {
        val refIdc = if (type == 7 || type == 8 || type == 5) 3 else 2
        val header = ((refIdc shl 5) or type).toByte()
        return byteArrayOf(header) + payload.toByteArray(Charsets.US_ASCII)
    }

    private fun annexB(vararg nals: ByteArray, fourByteStartCode: Boolean = true): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        nals.forEach { body ->
            if (fourByteStartCode) out.write(byteArrayOf(0, 0, 0, 1)) else out.write(byteArrayOf(0, 0, 1))
            out.write(body)
        }
        return out.toByteArray()
    }

    private fun avcc(vararg nals: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        nals.forEach { body ->
            val len = body.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(body)
        }
        return out.toByteArray()
    }

    /** 一次性解析（含收尾 flush），返回所有访问单元。 */
    private fun parseAll(bytes: ByteArray, chunkSize: Int = -1): List<H264AccessUnitParser.AccessUnit> {
        val parser = H264AccessUnitParser()
        val out = ArrayList<H264AccessUnitParser.AccessUnit>()
        if (chunkSize <= 0) {
            out += parser.feed(bytes)
        } else {
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + chunkSize, bytes.size)
                out += parser.feed(bytes, offset, end - offset)
                offset = end
            }
        }
        out += parser.flush()
        return out
    }

    private fun types(unit: H264AccessUnitParser.AccessUnit): List<Int> = unit.nals.map { it.type }

    private val sps = nal(7, "SPS-PAYLOAD")
    private val pps = nal(8, "PPS-PAYLOAD")
    private val idr = nal(5, "IDR-PAYLOAD")
    private val slice1 = nal(1, "SLICE-ONE")
    private val slice2 = nal(1, "SLICE-TWO")

    // ── Annex-B ─────────────────────────────────────────────────────────

    @Test
    fun annexBFourByteStartCodesAreParsedIntoAccessUnits() {
        val units = parseAll(annexB(sps, pps, idr, slice1, slice2))
        // 最后一个 NAL 要等下一个起始码才产出，所以 slice2 在 flush 里单独成一个 AU
        assertEquals(2, units.size)
        assertEquals(listOf(7, 8, 5), types(units[0]))
        assertTrue(units[0].keyframe)
        assertEquals(listOf(1), types(units[1]))
        assertFalse(units[1].keyframe)
    }

    @Test
    fun annexBThreeByteStartCodesAreParsed() {
        val units = parseAll(annexB(sps, pps, idr, slice1, slice2, fourByteStartCode = false))
        assertEquals(2, units.size)
        assertEquals(listOf(7, 8, 5), types(units[0]))
        assertEquals(listOf(1), types(units[1]))
    }

    @Test
    fun annexBChunkedFeedingGivesSameResultAsOneShot() {
        val bytes = annexB(sps, pps, idr, slice1, slice2)
        val expected = parseAll(bytes).map { types(it) }
        // 各种切分点：1 字节、3 字节（切在起始码中间）、7 字节、全部
        listOf(1, 3, 7, bytes.size).forEach { chunk ->
            val actual = parseAll(bytes, chunkSize = chunk).map { types(it) }
            assertEquals("chunkSize=$chunk", expected, actual)
        }
    }

    @Test
    fun annexBParsesMultipleAccessUnitsWithParameterSetsMidStream() {
        val sps2 = nal(7, "SPS2")
        val pps2 = nal(8, "PPS2")
        val idr2 = nal(5, "IDR2")
        val units = parseAll(
            annexB(sps, pps, idr, slice1, slice2, sps2, pps2, idr2, nal(1, "SLICE-THREE"), nal(1, "SLICE-FOUR")),
        )
        assertEquals(
            listOf(listOf(7, 8, 5), listOf(1), listOf(1), listOf(7, 8, 5), listOf(1)),
            units.map { types(it) },
        )
        assertEquals(listOf(true, false, false, true, false), units.map { it.keyframe })
    }

    // ── AVCC ────────────────────────────────────────────────────────────

    @Test
    fun avccLengthPrefixedNalsAreParsed() {
        // AVCC 带长度前缀 → 每个 NAL 都不需要"下一个起始码"就能定界，最后一个也在 feed 里产出。
        val units = parseAll(avcc(sps, pps, idr, slice1, slice2))
        assertEquals(listOf(listOf(7, 8, 5), listOf(1), listOf(1)), units.map { types(it) })
        assertTrue(units[0].keyframe)
        assertFalse(units[1].keyframe)
    }

    @Test
    fun avccChunkedFeedingGivesSameResult() {
        val bytes = avcc(sps, pps, idr, slice1, slice2)
        val expected = parseAll(bytes).map { types(it) }
        listOf(1, 2, 5, bytes.size).forEach { chunk ->
            assertEquals("chunkSize=$chunk", expected, parseAll(bytes, chunkSize = chunk).map { types(it) })
        }
        val parser = H264AccessUnitParser()
        parser.feed(bytes)
        assertEquals(H264AccessUnitParser.Format.AVCC, parser.format)
    }

    // ── SPS/PPS → codec-specific data ───────────────────────────────────

    @Test
    fun spsAndPpsAreExtractedAsAnnexBCodecSpecificData() {
        val parser = H264AccessUnitParser()
        assertNull(parser.codecSpecificData)
        parser.feed(annexB(sps, pps, idr, slice1))
        val csd = parser.codecSpecificData
        assertNotNull(csd)
        // csd 必须是 Annex-B（4 字节起始码 + 原始 payload），MediaCodec 才认
        assertArrayEquals(byteArrayOf(0, 0, 0, 1) + sps, csd!!.first)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1) + pps, csd.second)
        assertEquals(7, parser.sps!!.let { (it[4].toInt() and 0x1F) })
        assertEquals(8, parser.pps!!.let { (it[4].toInt() and 0x1F) })
    }

    @Test
    fun codecSpecificDataStaysNullUntilBothSpsAndPpsArrive() {
        val parser = H264AccessUnitParser()
        parser.feed(annexB(sps, nal(1, "ONLY-SLICE")))
        assertNull(parser.codecSpecificData)

        val parser2 = H264AccessUnitParser()
        parser2.feed(annexB(sps, pps, idr, slice1))
        assertNotNull(parser2.codecSpecificData)
    }

    // ── 输出 Annex-B / 边界情况 ─────────────────────────────────────────

    @Test
    fun toAnnexBPrependsFourByteStartCodes() {
        val units = parseAll(annexB(sps, pps, idr, slice1, slice2))
        val au = units[0]
        val out = au.toAnnexB()
        var offset = 0
        au.nals.forEach { nalUnit ->
            assertEquals(0, out[offset].toInt())
            assertEquals(0, out[offset + 1].toInt())
            assertEquals(0, out[offset + 2].toInt())
            assertEquals(1, out[offset + 3].toInt())
            assertArrayEquals(nalUnit.payload, out.copyOfRange(offset + 4, offset + 4 + nalUnit.payload.size))
            offset += 4 + nalUnit.payload.size
        }
        assertEquals(out.size, offset)
    }

    @Test
    fun garbageBeforeFirstStartCodeIsSkipped() {
        val garbage = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val bytes = garbage + annexB(sps, pps, idr, slice1, slice2)
        val units = parseAll(bytes)
        assertEquals(listOf(7, 8, 5), types(units[0]))
    }

    @Test
    fun emptyAndTinyInputsNeverThrow() {
        val parser = H264AccessUnitParser()
        assertTrue(parser.feed(ByteArray(0)).isEmpty())
        assertTrue(parser.feed(byteArrayOf(0)).isEmpty())
        assertTrue(parser.feed(byteArrayOf(0, 0)).isEmpty())
        assertTrue(parser.feed(byteArrayOf(0, 0, 0)).isEmpty())
        // 一段纯垃圾：不崩、不产出
        assertTrue(parser.feed(ByteArray(4096) { (it % 251).toByte() }).isEmpty())
        assertEquals(0, parser.flush().size)
    }

    @Test
    fun resetClearsParsedState() {
        val parser = H264AccessUnitParser()
        parser.feed(annexB(sps, pps, idr, slice1))
        assertNotNull(parser.sps)
        parser.reset()
        assertNull(parser.sps)
        assertNull(parser.pps)
        assertNull(parser.codecSpecificData)
        assertEquals(H264AccessUnitParser.Format.UNKNOWN, parser.format)
        // reset 之后能重新开始解析新流
        val units = ArrayList<H264AccessUnitParser.AccessUnit>()
        units += parser.feed(avcc(sps, pps, idr, slice1, slice2))
        units += parser.flush()
        assertEquals(3, units.size)
    }
}
