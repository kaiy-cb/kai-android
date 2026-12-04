package com.mobileagent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import com.mobileagent.execution.ShellExecutor
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * 后台虚拟屏可行性验证（**仅 debug 源集**，2026-10-29 用户需求）。
 *
 * 用户问题：能不能不把目标 App 切到前台，直接在"后台虚拟屏"里截它的屏、点它？
 * 这个 POC 用最少的代码把整条链路跑通并留下证据：
 *
 *  1. App 自己 `DisplayManager.createVirtualDisplay` 建一个虚拟屏，输出 Surface 用
 *     ImageReader 接住 —— 我们**拥有输出 Surface**，所以截图不需要 MediaProjection、
 *     不需要任何权限（这是相比"录制物理屏"的关键优势）。
 *  2. 把目标 App 启动到这个虚拟屏：
 *     - 先尝试 App 内 `ActivityOptions.setLaunchDisplayId`（无特权路径，可能被系统拒绝）；
 *     - 失败则回退 shell/root：`am start --display <id> -n <component>`（真机已验证可行）。
 *  3. 等一会，从 ImageReader 取帧 → 存 PNG（= 后台截图）。
 *  4. 用 `input -d <id> tap x y` 往虚拟屏注入点击，再取一帧，比较像素差异
 *     （= 后台操作生效的硬证据）。
 *  5. 释放虚拟屏。整个过程主屏/前台不变。
 *
 * 为什么不做成正式功能：正式版还要处理输入通道、FLAG_SECURE、音频、多实例、
 * 不同 ROM 的兼容性（见 docs/DESIGN-BACKGROUND-DISPLAY.md）。
 */
object VirtualDisplayProbe {

    private const val TAG = "VdispProbe"

    data class Outcome(
        val report: String,
        val pngPaths: List<String>,
    )

    suspend fun run(
        context: Context,
        shell: ShellExecutor,
        packageName: String,
        component: String?,
        width: Int = 1080,
        height: Int = 1920,
        dpi: Int = 420,
        tapX: Int = 540,
        tapY: Int = 220,
    ): Outcome {
        val sb = StringBuilder()
        val pngs = ArrayList<String>()
        val outDir = File("/sdcard/KAI/qa-test").apply { mkdirs() }
        var reader: ImageReader? = null
        var vd: VirtualDisplay? = null
        try {
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            val dm = context.getSystemService(DisplayManager::class.java)
            // 真机实测的 flag 权限阶梯（从"最有用"到"最保守"逐个尝试）：
            //   73 = PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH   ← 最理想
            //    9 = PUBLIC|OWN_CONTENT_ONLY
            //   65 = PUBLIC|SUPPORTS_TOUCH（无 OWN_CONTENT_ONLY，预期被拒：需要 MediaProjection）
            // TRUSTED(1<<10) 需要 ADD_TRUSTED_DISPLAY（系统权限），已排除。
            val candidates = listOf(73, 9, 65)
            var created: VirtualDisplay? = null
            val attempts = ArrayList<String>()
            for (flags in candidates) {
                val attempt = runCatching {
                    dm.createVirtualDisplay(
                        "kai-vd-poc",
                        width,
                        height,
                        dpi,
                        reader.surface,
                        flags,
                        null,
                        Handler(Looper.getMainLooper()),
                    )
                }
                if (attempt.isSuccess) {
                    created = attempt.getOrNull()
                    attempts.add("flags=$flags OK")
                    break
                }
                attempts.add("flags=$flags " + (attempt.exceptionOrNull()?.message?.take(80) ?: "?"))
            }
            sb.appendLine("create_attempts=" + attempts.joinToString(" | "))
            vd = created ?: throw IllegalStateException("所有 flag 组合都被拒绝")
            val displayId = vd.display.displayId
            sb.appendLine("virtual_display_id=$displayId size=${width}x$height dpi=$dpi")
            sb.appendLine("display_name=${vd.display.name} state=${vd.display.state}")

            // 1) 启动目标 App 到虚拟屏（先无特权路径，再特权回退）
            val launch = launchOnDisplay(context, shell, packageName, component, displayId)
            sb.appendLine("launch=" + launch)
            if (!launch.contains("OK")) {
                sb.appendLine("launch_failed_degraded=true")
            }
            Thread.sleep(3_000)

            // 2) 截第一帧
            val first = captureFrame(reader, outDir, "vdisp-1.png")
            first?.let { pngs.add(it.absolutePath) }
            sb.appendLine(
                "capture1=" + (first?.let { "${it.absolutePath} bytes=${it.length()}" } ?: "NULL"),
            )
            val firstBmp = first?.let { android.graphics.BitmapFactory.decodeFile(it.absolutePath) }
            firstBmp?.let {
                sb.appendLine("capture1_nonblank=" + isNonBlank(it) + " colors=" + distinctColorBucketCount(it))
            }

            // 3) 往虚拟屏注入点击
            val tap = shell.exec("input -d $displayId tap $tapX $tapY", timeoutMs = 10_000, asRoot = true)
            sb.appendLine("tap(" + tapX + "," + tapY + ")=ok:" + tap.ok + " out=" + (tap.stdout + tap.stderr).trim().take(120))
            Thread.sleep(2_000)

            // 4) 截第二帧并比较
            val second = captureFrame(reader, outDir, "vdisp-2.png")
            second?.let { pngs.add(it.absolutePath) }
            sb.appendLine(
                "capture2=" + (second?.let { "${it.absolutePath} bytes=${it.length()}" } ?: "NULL"),
            )
            val secondBmp = second?.let { android.graphics.BitmapFactory.decodeFile(it.absolutePath) }
            if (firstBmp != null && secondBmp != null) {
                sb.appendLine("frame_diff_ratio=" + diffRatio(firstBmp, secondBmp))
            }

            // 3.5) 滑动测试：如果 tap 的坐标落在非交互区，滑动一定能改变画面 —— 用它确认
            // "输入到底有没有路由到虚拟屏"（帧差 0 = 注入没生效，需要换输入通道）。
            val swipe = shell.exec(
                "input -d $displayId swipe 540 1500 540 500 300",
                timeoutMs = 10_000,
                asRoot = true,
            )
            sb.appendLine("swipe=ok:" + swipe.ok + " out=" + (swipe.stdout + swipe.stderr).trim().take(120))
            Thread.sleep(1_500)
            val third = captureFrame(reader, outDir, "vdisp-3.png")
            third?.let { pngs.add(it.absolutePath) }
            val thirdBmp = third?.let { android.graphics.BitmapFactory.decodeFile(it.absolutePath) }
            if (secondBmp != null && thirdBmp != null) {
                sb.appendLine("frame_diff_ratio_after_swipe=" + diffRatio(secondBmp, thirdBmp))
            }
            thirdBmp?.recycle()

            // 5) 目标 App 进程/Activity 是否真在跑
            val ps = shell.exec(
                "dumpsys activity activities 2>/dev/null | grep -c 'displayId=$displayId'",
                asRoot = true,
                timeoutMs = 10_000,
            )
            sb.appendLine("activity_rows_on_display=" + (ps.stdout + ps.stderr).trim())
            firstBmp?.recycle()
            secondBmp?.recycle()
        } catch (t: Throwable) {
            sb.appendLine("CRASH " + t.javaClass.simpleName + ": " + t.message)
        } finally {
            runCatching { vd?.release() }
            runCatching { reader?.close() }
        }
        return Outcome(sb.toString().trimEnd(), pngs)
    }

    private suspend fun launchOnDisplay(
        context: Context,
        shell: ShellExecutor,
        pkg: String,
        component: String?,
        displayId: Int,
    ): String {
        // 路径 A：App 内无特权启动（可能被 INTERACT_ACROSS_USERS 这类限制拒绝）
        val appAttempt = runCatching {
            val intent = if (component != null) {
                android.content.Intent().apply {
                    this.component = android.content.ComponentName.unflattenFromString(component)
                }
            } else {
                context.packageManager.getLaunchIntentForPackage(pkg)
                    ?: error("no launch intent for $pkg")
            }
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            val opts = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            context.startActivity(intent, opts.toBundle())
        }
        if (appAttempt.isSuccess) return "OK(app, no privilege)"

        val appErr = appAttempt.exceptionOrNull()
        val why = (appErr?.message ?: appErr?.javaClass?.simpleName ?: "?").take(90)

        // 路径 B：shell/root 启动（Shizuku 或 Magisk 都走这条）
        val target = component ?: (pkg + " (launcher)")
        val cmd = if (component != null) {
            "am start --display $displayId -n $component"
        } else {
            "am start --display $displayId -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER $pkg"
        }
        val r = shell.exec(cmd, asRoot = true, timeoutMs = 20_000)
        val out = (r.stdout + r.stderr).trim().replace("\n", " | ").take(220)
        return if (r.ok && !out.contains("Exception") && !out.contains("Error")) {
            "OK(shell fallback after app-denied: $why) | $out"
        } else {
            "FAILED app=$why shell=$out"
        }
    }

    private fun captureFrame(reader: ImageReader, dir: File, name: String): File? {
        var image: Image? = null
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            image = reader.acquireLatestImage()
            if (image != null) break
            Thread.sleep(120)
        }
        image ?: return null
        return try {
            val plane = image.planes[0]
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val paddedWidth = rowStride / pixelStride
            val buffer = plane.buffer
            // RGBA_8888 直接用像素数当 stride 复制；有些设备带 padding，先按 buffer 宽度解
            val bitmap = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            val cropped = if (paddedWidth != image.width) {
                Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            } else {
                bitmap
            }
            val f = File(dir, name)
            FileOutputStream(f).use { cropped.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (cropped !== bitmap) bitmap.recycle()
            cropped.recycle()
            f
        } finally {
            image.close()
        }
    }

    /** 非空白：取若干采样点，颜色差异足够大即视为有内容。 */
    private fun isNonBlank(bmp: Bitmap): Boolean = distinctColorBucketCount(bmp) >= 3

    private fun distinctColorBucketCount(bmp: Bitmap): Int {
        val buckets = HashSet<Int>()
        val stepX = (bmp.width / 24).coerceAtLeast(1)
        val stepY = (bmp.height / 24).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val p = bmp.getPixel(x, y)
                buckets.add((p and 0xF0F0F0) or ((p shr 4) and 0x0F0F0F))
                x += stepX
            }
            y += stepY
        }
        return buckets.size
    }

    /** 两帧差异比例（0..1）：相等=0，完全不同=1。用于证明"点击确实改变了画面"。 */
    private fun diffRatio(a: Bitmap, b: Bitmap): Double {
        if (a.width != b.width || a.height != b.height) return 1.0
        var changed = 0
        var total = 0
        val stepX = (a.width / 40).coerceAtLeast(1)
        val stepY = (a.height / 40).coerceAtLeast(1)
        var y = 0
        while (y < a.height) {
            var x = 0
            while (x < a.width) {
                val pa = a.getPixel(x, y)
                val pb = b.getPixel(x, y)
                val dr = abs(((pa shr 16) and 0xFF) - ((pb shr 16) and 0xFF))
                val dg = abs(((pa shr 8) and 0xFF) - ((pb shr 8) and 0xFF))
                val db = abs((pa and 0xFF) - (pb and 0xFF))
                if (dr + dg + db > 40) changed++
                total++
                x += stepX
            }
            y += stepY
        }
        return if (total == 0) 0.0 else changed.toDouble() / total
    }
}
