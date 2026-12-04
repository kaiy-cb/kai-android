package com.mobileagent.tools.memory

import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.prop
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 内存工具组（2026-11-16，逆向审计 P0 第一条）：
 * 这是「改游戏数值/血量/坐标」的地基——maps 选段、按类型读写、数值扫描、变值筛选、指针链。
 *
 * 实现走 root 的 `/proc/<pid>/mem` + toybox `dd iflag=skip_bytes,count_bytes`（真机已验证支持），
 * 不依赖 Frida/CLI，断网也能用。安全边界：只在 root 下运行、只读/写调用方指定的地址或已扫描出的地址，
 * 危险操作（写内存）走 HIGH 风险审批。
 */
@Singleton
class MemOpsTool @Inject constructor(
    private val shell: com.mobileagent.execution.ShellExecutor,
) : AgentTool {

    override val name = "mem_ops"
    override val description =
        "读写/搜索其他进程内存（需 root）：maps 看内存段，read 按地址读，write 按类型改值，scan 按数值扫描，filter 做变值筛选，pointer 走指针链。"
    override val parameters = schemaObject(
        properties = mapOf(
            "action" to prop("string", "maps | read | write | scan | filter | pointer"),
            "pid" to prop("integer", "目标进程 pid"),
            "address" to prop("string", "十六进制或十进制地址，如 0x7ffc1234"),
            "size" to prop("integer", "read 的字节数（默认 64，最多 4096）"),
            "type" to prop("string", "u8/u16/u32/u64/i32/i64/f32/f64/utf8/bytes"),
            "value" to prop("string", "要写入或搜索的值（bytes 用十六进制串，utf8 用文本）"),
            "range" to prop("string", "scan/filter 的地址范围 start-end（十六进制，可省略=rw-p 匿名段）"),
            "maxHits" to prop("integer", "最多返回多少个命中（默认 16）"),
            "filter" to prop("string", "changed | increased | decreased | unchanged | eq"),
            "offsets" to prop("string", "pointer 的偏移链，逗号分隔，如 0x20,0x8"),
        ),
        required = listOf("action", "pid"),
    )
    override val risk = ToolRisk.HIGH

    private data class Snapshot(
        val type: String,
        val addresses: List<Long>,
        val values: List<Double>,
        /** 每个命中的存储形式：bin=二进制打包；text=十进制文本（数字按字符串存的场景）。 */
        val reprs: List<String> = emptyList(),
        /** 每个命中的字节宽度（bin 与 text 宽度不同，filter 回读要按各自宽度）。 */
        val widths: List<Int> = emptyList(),
    )

    private val scans = ConcurrentHashMap<String, Snapshot>()

    override suspend fun execute(args: JsonObject): ToolResult {
        val action = args.str("action")?.lowercase() ?: return ToolResult.error("缺少 action")
        val pid = args["pid"]?.jsonPrimitive?.int ?: return ToolResult.error("缺少 pid")
        if (!runCatching { shell.hasRoot() }.getOrDefault(false)) {
            return ToolResult.error("需要 root：内存读写只能以 root 身份访问 /proc/<pid>/mem。")
        }
        return when (action) {
            "maps" -> maps(pid)
            "read" -> read(pid, args)
            "write" -> write(pid, args)
            "scan" -> scan(pid, args)
            "filter" -> filter(pid, args)
            "pointer" -> pointer(pid, args)
            else -> ToolResult.error("action 只能是 maps/read/write/scan/filter/pointer")
        }
    }

    private suspend fun maps(pid: Int): ToolResult {
        val r = shell.exec("cat /proc/$pid/maps", asRoot = true, timeoutMs = 20_000)
        if (r.exitCode != 0) return ToolResult.error("读 maps 失败：${r.stderr.take(300)}")
        val regions = MemoryFormat.parseMaps(r.stdout)
        if (regions.isEmpty()) return ToolResult.error("进程 $pid 没有可读内存段（pid 对吗？）")
        val rw = regions.filter { it.writable && it.anonymous }
        val sb = StringBuilder()
        sb.appendLine("进程 $pid 共 ${regions.size} 个段；可写匿名段 ${rw.size} 个（改数值优先看这些）：")
        rw.take(40).forEach {
            sb.appendLine("  ${hex(it.start)}-${hex(it.end)}  ${it.perms}  ${kb(it.size)}  ${it.path}")
        }
        if (rw.size > 40) sb.appendLine("  …其余 ${rw.size - 40} 个省略")
        val others = regions.filter { it.writable && !it.anonymous }.take(10)
        if (others.isNotEmpty()) {
            sb.appendLine("另有文件映射可写段（一般不改）：")
            others.forEach { sb.appendLine("  ${hex(it.start)}-${hex(it.end)}  ${it.perms}  ${it.path}") }
        }
        return ToolResult.ok(sb.toString().trim())
    }

    private suspend fun read(pid: Int, args: JsonObject): ToolResult {
        val addr = parseAddr(args.str("address")) ?: return ToolResult.error("address 必须是十六进制/十进制地址")
        val size = ((args["size"]?.jsonPrimitive?.int) ?: 64).coerceIn(1, 4096)
        val hex = readHex(pid, addr, size) ?: return ToolResult.error("读 $size 字节失败（段不存在或无权限）")
        val bytes = MemoryFormat.parseHex(hex)
        val type = args.str("type")?.lowercase() ?: "u32"
        val decoded = MemoryFormat.decode(type, bytes)
        val sb = StringBuilder()
        sb.appendLine("地址 ${hex(addr)} 读取 ${bytes.size} 字节")
        sb.appendLine("hex: ${hex.take(2048)}")
        if (decoded != null) sb.appendLine("$type: $decoded")
        return ToolResult.ok(sb.toString().trim())
    }

    private suspend fun write(pid: Int, args: JsonObject): ToolResult {
        val addr = parseAddr(args.str("address")) ?: return ToolResult.error("address 必须是十六进制/十进制地址")
        val type = args.str("type")?.lowercase() ?: "u32"
        val value = args.str("value") ?: return ToolResult.error("缺少 value")
        val bytes = MemoryFormat.encode(type, value) ?: return ToolResult.error("无法把 $value 按 $type 打包")
        val hex = MemoryFormat.toHex(bytes)
        // 写 /proc/pid/mem 必须字节级 seek；toybox dd 支持 oflag=seek_bytes。
        val cmd = "echo '$hex' | xxd -r -p | dd of=/proc/$pid/mem oflag=seek_bytes seek=$addr bs=4096 conv=notrunc status=none"
        val w = shell.exec(cmd, asRoot = true, timeoutMs = 20_000)
        if (w.exitCode != 0) return ToolResult.error("写入失败：${w.stderr.take(300)}")
        val back = readHex(pid, addr, bytes.size)
        val ok = back != null && back == hex
        val sb = StringBuilder()
        sb.appendLine("写入 ${hex(addr)} ← $type=$value (${bytes.size} 字节)")
        sb.appendLine("回读: ${back ?: "失败"}  ${if (ok) "一致" else "不一致（可能被进程改写或该段不可写）"}")
        return if (ok) ToolResult.ok(sb.toString().trim()) else ToolResult.error(sb.toString().trim())
    }

    private suspend fun scan(pid: Int, args: JsonObject): ToolResult {
        val type = args.str("type")?.lowercase() ?: "u32"
        val value = args.str("value") ?: return ToolResult.error("缺少 value")
        val binaryNeedle = MemoryFormat.encode(type, value) ?: return ToolResult.error("无法把 $value 按 $type 打包")
        // 数值型同时搜「二进制打包 + 十进制文本」两种存储形式：环境变量/配置/部分游戏按文本存数字
        // （真机取证 2026-11-16：只按打包形式扫栈上的 "112233" 会 0 命中——老 bug 根因）。
        val needles: List<Pair<String, ByteArray>> =
            listOf("bin" to binaryNeedle) + MemoryFormat.asciiNeedles(type, value).map { "text" to it }
        val maxHits = ((args["maxHits"]?.jsonPrimitive?.int) ?: 16).coerceIn(1, 128)
        val regions = candidateRegions(pid, args.str("range"))
        if (regions.isEmpty()) return ToolResult.error("没有可扫描的内存段（可用 range 指定 start-end）")
        val hits = ArrayList<Long>()
        val values = ArrayList<Double>()
        val reprs = ArrayList<String>()
        val widths = ArrayList<Int>()
        var scanned = 0L
        val capBytes = 64L * 1024 * 1024
        val chunk = 1 shl 20
        var truncated = false
        for (region in regions) {
            if (hits.size >= maxHits || scanned >= capBytes) { truncated = true; break }
            val start = region.start
            val end = minOf(region.end, start + capBytes - scanned)
            var off = start
            // 跨块拼接的尾部按 needle 各自维护；换段即重置（跨内存段不存在边界延续）
            val carries = MutableList(needles.size) { ByteArray(0) }
            while (off < end && hits.size < maxHits && scanned < capBytes) {
                val len = minOf(chunk.toLong(), end - off).toInt()
                val hex = readHex(pid, off, len)
                scanned += len
                if (hex != null) {
                    val buf = MemoryFormat.parseHex(hex)
                    for (ni in needles.indices) {
                        if (hits.size >= maxHits) break
                        val (repr, needle) = needles[ni]
                        val cs = MemoryFormat.scanChunk(carries[ni], buf, needle, maxHits - hits.size)
                        carries[ni] = cs.carry
                        val mergedOffBase = cs.merged.size - buf.size
                        for (rel in cs.hits) {
                            val mergedOff = rel + mergedOffBase
                            hits.add(off + rel)
                            widths.add(needle.size)
                            reprs.add(repr)
                            values.add(
                                if (repr == "bin") numeric(cs.merged, mergedOff, type)
                                else textNumeric(cs.merged, mergedOff, needle.size),
                            )
                        }
                    }
                }
                off += len
            }
        }
        if (hits.isEmpty()) {
            return ToolResult.ok(
                "扫描了 ${kb(scanned)}，没有找到 $type=$value（已同时搜索二进制打包与十进制文本两种形式；可换 range 或换类型/值）",
            )
        }
        scans[scanKey(pid, type, value)] = Snapshot(type, hits, values, reprs, widths)
        val sb = StringBuilder()
        sb.appendLine("找到 ${hits.size} 处 $type=$value（扫描 ${kb(scanned)}${if (truncated) "，已到上限" else ""}）：")
        hits.take(maxHits).forEachIndexed { i, a ->
            sb.appendLine("  ${hex(a)}  [${if (reprs.getOrElse(i) { "bin" } == "text") "文本" else "二进制"}]")
        }
        sb.appendLine("下一步：mem_ops action=filter pid=$pid type=$type value=$value filter=changed 可筛选「变了的地址」。")
        return ToolResult.ok(sb.toString().trim())
    }

    private suspend fun filter(pid: Int, args: JsonObject): ToolResult {
        val type = args.str("type")?.lowercase() ?: "u32"
        val value = args.str("value") ?: return ToolResult.error("缺少 value（要和上次 scan 一致）")
        val key = scanKey(pid, type, value)
        val snap = scans[key] ?: return ToolResult.error("没有这个 pid/类型/值的扫描记录：先 scan 一次")
        val cond = args.str("filter")?.lowercase() ?: "changed"
        val defaultWidth = MemoryFormat.encode(type, value)?.size ?: 4
        val kept = ArrayList<Long>()
        val keptValues = ArrayList<Double>()
        val keptReprs = ArrayList<String>()
        val keptWidths = ArrayList<Int>()
        for ((i, addr) in snap.addresses.withIndex()) {
            val repr = snap.reprs.getOrElse(i) { "bin" }
            val width = snap.widths.getOrElse(i) { defaultWidth }
            val hex = readHex(pid, addr, width) ?: continue
            val bytes = MemoryFormat.parseHex(hex)
            val now = if (repr == "text") textNumeric(bytes, 0, width) else numeric(bytes, 0, type)
            val old = snap.values.getOrElse(i) { Double.NaN }
            val bothNaN = old.isNaN() && now.isNaN()
            val keep = when (cond) {
                "changed" -> !bothNaN && now != old
                "increased" -> !old.isNaN() && !now.isNaN() && now > old
                "decreased" -> !old.isNaN() && !now.isNaN() && now < old
                "unchanged" -> bothNaN || now == old
                "eq" -> now == value.toDoubleOrNull()
                else -> !bothNaN && now != old
            }
            if (keep) {
                kept.add(addr); keptValues.add(now); keptReprs.add(repr); keptWidths.add(width)
            }
        }
        scans[key] = Snapshot(type, kept, keptValues, keptReprs, keptWidths)
        val sb = StringBuilder()
        sb.appendLine("筛选 $cond：剩 ${kept.size} 个地址")
        kept.take(32).forEachIndexed { i, a -> sb.appendLine("  ${hex(a)}  = ${keptValues.getOrElse(i) { Double.NaN }}") }
        return ToolResult.ok(sb.toString().trim())
    }

    private suspend fun pointer(pid: Int, args: JsonObject): ToolResult {
        val base = parseAddr(args.str("address")) ?: return ToolResult.error("address 必须是十六进制/十进制地址")
        val type = args.str("type")?.lowercase()?.takeIf { it in setOf("u32", "u64", "i32", "i64") } ?: "u64"
        val ptrSize = if (type.endsWith("32")) 4 else 8
        val offsets = (args.str("offsets") ?: "").split(',')
            .mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() }?.let { s -> parseAddr(s) } }
        var addr = base
        val sb = StringBuilder()
        sb.appendLine("起点 ${hex(addr)}")
        for ((i, off) in offsets.withIndex()) {
            val hexPtr = readHex(pid, addr, ptrSize) ?: return ToolResult.error("读指针失败 @ ${hex(addr)}")
            val ptr = MemoryFormat.parseHex(hexPtr).foldIndexed(0L) { idx, acc, b -> acc or ((b.toLong() and 0xFF) shl (8 * idx)) }
            sb.appendLine("  [${i}] ${hex(addr)} -> ${hex(ptr)}")
            addr = ptr + off
        }
        val vt = if (type.endsWith("32")) "u32" else "u64"
        val fin = readHex(pid, addr, if (vt == "u32") 4 else 8)?.let { MemoryFormat.decode(vt, MemoryFormat.parseHex(it)) }
        sb.appendLine("终点 ${hex(addr)} 值($vt)=${fin ?: "读取失败"}")
        return ToolResult.ok(sb.toString().trim())
    }

    // ---- 低层 ----

    private suspend fun readHex(pid: Int, addr: Long, size: Int): String? {
        if (size <= 0) return null
        val cmd = "dd if=/proc/$pid/mem iflag=skip_bytes,count_bytes skip=$addr count=$size bs=4096 status=none 2>/dev/null | xxd -p | tr -d '\\n'"
        val r = shell.exec(cmd, asRoot = true, timeoutMs = 30_000)
        val out = r.stdout.trim()
        if (r.exitCode != 0 || out.isEmpty()) return null
        return out
    }

    private suspend fun candidateRegions(pid: Int, range: String?): List<MemoryFormat.Region> {
        val explicit = range?.let { parseRange(it) }
        if (explicit != null) return listOf(explicit)
        val r = shell.exec("cat /proc/$pid/maps", asRoot = true, timeoutMs = 20_000)
        if (r.exitCode != 0) return emptyList()
        val all = MemoryFormat.parseMaps(r.stdout)
        return all.filter { reg ->
            reg.readable && reg.writable && reg.anonymous && reg.size in 1..(64L * 1024 * 1024)
        }.ifEmpty {
            // 有些进程没有匿名 rw 段（或 maps 权限不同）：退回 [stack]/[heap]
            all.filter { it.readable && it.writable && (it.path.contains("[stack]") || it.path.contains("[heap]")) }
        }
    }

    private fun parseRange(s: String): MemoryFormat.Region? {
        val parts = s.split('-', limit = 2)
        if (parts.size != 2) return null
        val start = parseAddr(parts[0]) ?: return null
        val end = parseAddr(parts[1]) ?: return null
        if (end <= start) return null
        return MemoryFormat.Region(start, end, "rw-p", "range")
    }

    private fun parseAddr(s: String?): Long? {
        val t = s?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return null
        if (t.isEmpty()) return null
        return t.toLongOrNull(16) ?: t.toLongOrNull(10)
    }

    /** 文本形式的数值解读：按 ASCII 读 width 字节、去掉尾部 NUL/空格再转数字；转不出为 NaN。 */
    private fun textNumeric(buf: ByteArray, off: Int, len: Int): Double {
        if (off < 0 || off + len > buf.size || len <= 0) return Double.NaN
        val s = buf.copyOfRange(off, off + len).toString(Charsets.US_ASCII).trimEnd('\u0000', ' ')
        return s.toDoubleOrNull() ?: Double.NaN
    }

    private fun numeric(buf: ByteArray, off: Int, type: String): Double = when (type) {
        "f32", "float" ->
            if (off + 4 <= buf.size) java.lang.Float.intBitsToFloat(MemoryFormat.leInt(buf, off)).toDouble() else Double.NaN
        "f64", "double" ->
            if (off + 8 <= buf.size) java.lang.Double.longBitsToDouble(MemoryFormat.leLong(buf, off)).toDouble() else Double.NaN
        "u8", "i8", "byte" -> (buf[off].toInt() and 0xFF).toDouble()
        "u16", "i16" -> if (off + 2 <= buf.size) (MemoryFormat.leInt(buf, off) and 0xFFFF).toDouble() else Double.NaN
        "u64", "i64" -> if (off + 8 <= buf.size) MemoryFormat.leLong(buf, off).toDouble() else Double.NaN
        else -> if (off + 4 <= buf.size) MemoryFormat.leInt(buf, off).toDouble() else Double.NaN
    }

    
    private fun scanKey(pid: Int, type: String, value: String) = "$pid|$type|$value"
    private fun hex(v: Long) = "0x" + java.lang.Long.toHexString(v)
    private fun kb(n: Long) = if (n >= 1024 * 1024) "${n / 1024 / 1024}MB" else "${n / 1024}KB"

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNullSafe()

    private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? =
        runCatching { content }.getOrNull()?.takeIf { it.isNotBlank() }
}



