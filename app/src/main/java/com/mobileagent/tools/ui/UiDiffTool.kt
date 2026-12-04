package com.mobileagent.tools.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** 两张同尺寸截图的像素差异（纯逻辑，可单测）：改动率 + 变化区域包围盒。 */
object ImageDiff {

    data class Result(val changedPixels: Int, val totalPixels: Int, val changedPct: Double, val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val hasChange: Boolean get() = changedPixels > 0
        fun describe(): String = if (!hasChange) "无差异" else
            "差异 ${"%.2f".format(changedPct)}%（${changedPixels}/${totalPixels} 像素），区域 x[$left..$right] y[$top..$bottom]"
    }

    /** 逐像素比较（ARGB）；[tolerance] 为单通道允许误差（默认 8）。 */
    fun compare(a: IntArray, b: IntArray, width: Int, height: Int, tolerance: Int = 8): Result {
        require(a.size == b.size) { "两张图尺寸必须一致" }
        var changed = 0
        var left = width; var top = height; var right = -1; var bottom = -1
        for (i in a.indices) {
            val pa = a[i]; val pb = b[i]
            val dr = kotlin.math.abs(((pa shr 16) and 0xff) - ((pb shr 16) and 0xff))
            val dg = kotlin.math.abs(((pa shr 8) and 0xff) - ((pb shr 8) and 0xff))
            val db = kotlin.math.abs((pa and 0xff) - (pb and 0xff))
            if (dr > tolerance || dg > tolerance || db > tolerance) {
                changed++
                val x = i % width; val y = i / width
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
        }
        val total = a.size
        return Result(changed, total, if (total == 0) 0.0 else changed * 100.0 / total, left, top, right, bottom)
    }
}

/**
 * 前端/UI 真机截图对比（用户点名项）：改前/改后两张图 → 差异百分比 + 热区图。
 *
 * 用途：UI 调整、设计稿还原度、回归验证"只改了该改的地方"。
 */
@Singleton
class UiDiffTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cases: CaseStore,
) : AgentTool {

    override val name = "ui_diff"
    override val description =
        "对比两张截图的差异。"
    override val parameters = schemaObject(
        properties = mapOf(
            "before" to prop("string"),
            "after" to prop("string"),
            "width" to prop("integer"),
            "tolerance" to prop("integer"),
        ),
        required = listOf("before", "after"),
    )

    override val risk = ToolRisk.LOW

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val before = args.str("before")?.trim() ?: return@withContext ToolResult.error("缺少 before")
        val after = args.str("after")?.trim() ?: return@withContext ToolResult.error("缺少 after")
        val targetWidth = (args["width"]?.toString()?.toIntOrNull() ?: 720).coerceIn(120, 2000)
        val tolerance = (args["tolerance"]?.toString()?.toIntOrNull() ?: 8).coerceIn(0, 64)
        val a0 = BitmapFactory.decodeFile(before) ?: return@withContext ToolResult.error("读不了 before：$before")
        val b0 = BitmapFactory.decodeFile(after) ?: return@withContext ToolResult.error("读不了 after：$after")
        val h = { src: Bitmap -> (src.height.toLong() * targetWidth / src.width).toInt().coerceAtLeast(1) }
        val wa = targetWidth; val ha = h(a0); val wb = targetWidth; val hb = h(b0)
        val a = if (a0.width == wa && a0.height == ha) a0 else Bitmap.createScaledBitmap(a0, wa, ha, true)
        val b = if (b0.width == wb && b0.height == hb) b0 else Bitmap.createScaledBitmap(b0, wb, hb, true)
        // 高度可能因四舍五入略不同：统一到较小高度
        val w = minOf(a.width, b.width); val hh = minOf(a.height, b.height)
        val pa = IntArray(w * hh); val pb = IntArray(w * hh)
        val aa = if (a.width == w && a.height == hh) a else Bitmap.createScaledBitmap(a, w, hh, true)
        val bb = if (b.width == w && b.height == hh) b else Bitmap.createScaledBitmap(b, w, hh, true)
        aa.getPixels(pa, 0, w, 0, 0, w, hh)
        bb.getPixels(pb, 0, w, 0, 0, w, hh)
        val diff = ImageDiff.compare(pa, pb, w, hh, tolerance)

        // 热区图：差异像素标红
        val heat = IntArray(w * hh)
        for (i in heat.indices) {
            val p = pa[i]; val q = pb[i]
            val dr = kotlin.math.abs(((p shr 16) and 0xff) - ((q shr 16) and 0xff))
            val dg = kotlin.math.abs(((p shr 8) and 0xff) - ((q shr 8) and 0xff))
            val db = kotlin.math.abs((p and 0xff) - (q and 0xff))
            heat[i] = if (dr > tolerance || dg > tolerance || db > tolerance) 0xFFFF0000.toInt()
            else (0x33000000 or (p and 0x00FFFFFF))
        }
        val heatBmp = Bitmap.createBitmap(w, hh, Bitmap.Config.ARGB_8888)
        heatBmp.setPixels(heat, 0, w, 0, 0, w, hh)
        val outFile = cases.currentDir()?.let { File(it, "ui-diff-" + System.currentTimeMillis() + ".png") }
            ?: File(context.cacheDir, "ui-diff-" + System.currentTimeMillis() + ".png")
        runCatching { FileOutputStream(outFile).use { heatBmp.compress(Bitmap.CompressFormat.PNG, 90, it) } }
        aa.recycle(); bb.recycle(); heatBmp.recycle()
        if (outFile.isFile) {
            cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "UI 截图对比", diff.describe(), outFile.absolutePath))
        }
        ToolResult.ok(
            "对比 ${before}\n  vs ${after}\n\n${diff.describe()}\n" +
                "统一尺寸：${w}x${hh}（容差 $tolerance）\n热区图：${if (outFile.isFile) outFile.absolutePath else "(保存失败)"}\n" +
                if (diff.hasChange) "结论：有可见变化，重点看热区图里标红的区域是否就是你要改的地方。" else "结论：两张图基本一致（可能是尺寸/缩放不同，或改动不可见）。",
        )
    }
}
