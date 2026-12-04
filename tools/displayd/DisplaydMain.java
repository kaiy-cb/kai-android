package com.mobileagent.displayd;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.Socket;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * KAI 特权显示守护进程（2026-11-01 通用虚拟屏方案 MVP）。
 *
 * 为什么需要独立进程：普通 App 没有 ADD_TRUSTED_DISPLAY 权限，建出来的虚拟屏在非默认
 * DisplayGroup → 部分游戏（Unity6+Vulkan）原生崩溃、子 Activity 会跳回主屏。
 * 本进程由 KAI 通过 root 以 shell/root 身份启动（`su` + `app_process`，见 tools/displayd/build-displayd.ps1），
 * 用 com.android.shell 的 package context 建 **TRUSTED** 虚拟屏，从而对所有 App 通用。
 *
 * 协议（TCP 127.0.0.1，单客户端，文本行命令 + 可选二进制负载）：
 *   HELLO <token>                       -> HELLO_OK pid=<pid> flags=<flags>
 *   OPEN <w> <h> <dpi> <pkg> <component|->  -> OK <displayId> | ERR <message>
 *   JPEG <maxWidth> <quality>           -> FRAME <len>\n<bytes> | NOFRAME
 *   SHOT                                -> PNG <len>\n<bytes> | ERR <message>
 *   TAP <x> <y>                         -> OK | ERR <message>
 *   SWIPE <x1> <y1> <x2> <y2> <ms>      -> OK | ERR <message>
 *   KEY <keycode>                       -> OK | ERR <message>
 *   STATUS                              -> STATUS display=<id> pkg=<pkg> alive=<0|1> frames=<n> flags=<flags> warning=<text>
 *   CLOSE                               -> OK <message>
 *   PING                                -> PONG
 *   QUIT                                -> BYE
 *
 * 生命周期：socket 断开或 QUIT/CLOSE 时强制停止目标 App 并释放虚拟屏，绝不把 App 迁回主屏。
 */
public final class DisplaydMain {

    private static final String TAG = "KAIDISPLAYD";

    public static void main(String[] args) {
        int port = -1;
        String token = "";
        String logPath = "/data/local/tmp/kai-displayd.log";
        for (int i = 0; i + 1 < args.length; i++) {
            if ("--port".equals(args[i])) port = Integer.parseInt(args[i + 1]);
            else if ("--token".equals(args[i])) token = args[i + 1];
            else if ("--log".equals(args[i])) logPath = args[i + 1];
        }
        if (port <= 0 || token.isEmpty()) {
            log(logPath, "FATAL: 需要 --port/--token");
            System.exit(2);
        }
        try {
            new DisplaydMain(port, token, logPath).serve();
        } catch (Throwable t) {
            log(logPath, "FATAL " + t);
            System.exit(1);
        }
    }

    private final int port;
    private final String token;
    private final String logPath;
    private Context ctx;
    private DisplayManager dm;
    private VirtualDisplay vd;
    private ImageReader reader;
    private int displayId = -1;
    private int width;
    private int height;
    private int dpi = 420;
    private String pkg = "";
    private String component = "";
    private int flagsUsed;
    private long frames;
    private final Object frameLock = new Object();
    private volatile Bitmap lastFrame;
    // 预览帧缓存（2026-11-01 帧率优化）：同一帧不重复编码；KAI 每 ~60ms 来要一次，
    // 没新帧就直接把上次编码好的 JPEG 原样返回，省掉 8MB RGBA→Bitmap→缩放→JPEG 的开销。
    private volatile byte[] cachedJpeg;
    private volatile long cachedJpegAt;
    private volatile int cachedJpegWidth;
    private volatile int cachedJpegQuality;
    // 预览编码统计（真机调帧率用）
    private long jpegCount;
    private long jpegMs;
    private String warning = "";

    private DisplaydMain(int port, String token, String logPath) {
        this.port = port;
        this.token = token;
        this.logPath = logPath;
    }

    private void serve() throws Exception {
        android.os.Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context systemCtx = (Context) at.getMethod("getSystemContext").invoke(thread);
        // 关键：DisplayManager 的 packageName 校验要求"包名属于调用 uid"。本进程是 shell/root 身份，
        // 用 com.android.shell 的 package context（com.android.shell 的 owner uid = shell 2000），
        // 才能通过 "packageName must match the calling uid"。
        try {
            ctx = systemCtx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
        } catch (Throwable t) {
            ctx = systemCtx;
        }
        dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        log(logPath, "READY port=" + port + " pkgCtx=" + ctx.getPackageName());

        ServerSocket server = new ServerSocket(port, 2, InetAddress.getByName("127.0.0.1"));
        try {
            // 单客户端守护：KAI 连接后一直服务到 socket 断开；断开即退出（否则 KAI 崩溃/被杀会留孤儿进程）。
            // 30s 没人连（KAI 启动失败）也退出，避免占内存/端口。
            server.setSoTimeout(30_000);
            Socket socket;
            try {
                socket = server.accept();
            } catch (java.net.SocketTimeoutException timeout) {
                log(logPath, "NO_CLIENT_TIMEOUT exit");
                return;
            }
            try {
                handle(socket);
            } catch (Throwable t) {
                log(logPath, "SESSION_ERR " + t);
            } finally {
                try { socket.close(); } catch (Throwable ignored) { }
                safeClose("socket-closed");
            }
        } finally {
            try { server.close(); } catch (Throwable ignored) { }
            safeClose("daemon-exit");
            log(logPath, "DAEMON_EXIT pid=" + android.os.Process.myPid());
        }
    }

    private void handle(Socket socket) throws Exception {
        socket.setSoTimeout(15_000);
        // 帧率关键：预览是"每帧一次小请求/响应"，Nagle 算法会把小包攒 40ms 再发 → 预览只有 ~14fps。
        socket.setTcpNoDelay(true);
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
        OutputStream rawOut = socket.getOutputStream();
        BufferedOutputStream out = new BufferedOutputStream(rawOut);

        String hello = in.readLine();
        if (hello == null || !hello.startsWith("HELLO ")) {
            out.write("ERR 需要 HELLO\n".getBytes("UTF-8"));
            out.flush();
            return;
        }
        if (!token.equals(hello.substring(6).trim())) {
            out.write("ERR token\n".getBytes("UTF-8"));
            out.flush();
            return;
        }
        sendLine(out, "HELLO_OK pid=" + android.os.Process.myPid() + " flags=" + flagsUsed);

        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if ("QUIT".equals(line)) {
                sendLine(out, "BYE");
                safeClose("quit");
                return;
            }
            String reply = handleCommand(line, out);
            if (reply != null) sendLine(out, reply);
        }
    }

    /** 处理一条命令；返回单行回复（二进制帧已在方法内直接写出）。 */
    private String handleCommand(String line, BufferedOutputStream out) throws Exception {
        String[] a = line.split("\\s+");
        String cmd = a[0];
        switch (cmd) {
            case "PING":
                return "PONG";
            case "OPEN": {
                if (a.length < 6) return "ERR OPEN 参数不足";
                int w = parseInt(a[1], 1080);
                int h = parseInt(a[2], 1920);
                int d = parseInt(a[3], 420);
                String p = a[4];
                String comp = "-".equals(a[5]) ? "" : a[5];
                return open(w, h, d, p, comp);
            }
            case "JPEG": {
                int maxW = a.length > 1 ? parseInt(a[1], 480) : 480;
                int q = a.length > 2 ? parseInt(a[2], 70) : 70;
                previewMaxW = Math.max(1, maxW);
                previewQuality = Math.max(10, Math.min(100, q));
                // 帧率优化：优先拿生产者线程已经编码好的最新帧（≈零延迟）；
                // 缓存太旧/还没出帧时才回退同步转换+编码。
                byte[] jpeg = latestJpeg;
                long seq = latestJpegSeq;
                if (jpeg == null || System.currentTimeMillis() - latestJpegAt > 400) {
                    jpeg = captureJpeg(maxW, q);
                    seq = frames;
                }
                if (jpeg == null) return "NOFRAME";
                out.write(("FRAME " + jpeg.length + " " + seq + "\n").getBytes("UTF-8"));
                out.write(jpeg);
                out.flush();
                return null;
            }
            case "SHOT": {
                byte[] png = capturePng();
                if (png == null) return "ERR 没有画面（还没渲染/不产帧）";
                out.write(("PNG " + png.length + "\n").getBytes("UTF-8"));
                out.write(png);
                out.flush();
                return null;
            }
            case "TAP": {
                if (a.length < 3) return "ERR TAP 参数不足";
                return execInput("tap " + parseInt(a[1], 0) + " " + parseInt(a[2], 0));
            }
            case "SWIPE": {
                if (a.length < 6) return "ERR SWIPE 参数不足";
                return execInput("swipe " + parseInt(a[1], 0) + " " + parseInt(a[2], 0) + " "
                        + parseInt(a[3], 0) + " " + parseInt(a[4], 0) + " " + parseInt(a[5], 300));
            }
            case "KEY": {
                if (a.length < 2) return "ERR KEY 参数不足";
                return execInput("keyevent " + a[1]);
            }
            case "STATUS":
                return statusLine();
            case "PROBE": {
                int ms = a.length > 1 ? parseInt(a[1], 3000) : 3000;
                // 生产者线程是 ImageReader 的唯一消费者；探针临时接管，测完再交还。
                stopProducer();
                String probe = probeFrames(ms);
                startProducer();
                return probe;
            }
            case "CLOSE": {
                String msg = safeClose("client-close");
                return "OK " + msg;
            }
            default:
                return "ERR 未知命令 " + cmd;
        }
    }

    private String open(int w, int h, int d, String packageName, String comp) {
        safeClose("reopen");
        width = w;
        height = h;
        dpi = d;
        pkg = packageName;
        component = comp;
        frames = 0;
        warning = "";
        try {
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
            Surface surface = reader.getSurface();
            int[] candidates = new int[]{3137 /*PUBLIC|TOUCH|TRUSTED|OWN_FOCUS*/, 1089 /*PUBLIC|TOUCH|TRUSTED*/,
                    72 /*PUBLIC|OWN_CONTENT_ONLY|TOUCH*/, 65 /*PUBLIC|TOUCH*/};
            Throwable last = null;
            for (int flags : candidates) {
                try {
                    vd = dm.createVirtualDisplay("kai-trusted-display", w, h, d, surface, flags, null, null);
                    flagsUsed = flags;
                    last = null;
                    break;
                } catch (Throwable t) {
                    last = t;
                    log(logPath, "CREATE_FLAGS_FAIL flags=" + flags + " " + t);
                }
            }
            if (vd == null) {
                closeInternal();
                return "ERR 创建虚拟屏失败：" + (last == null ? "unknown" : last.toString());
            }
            displayId = vd.getDisplay().getDisplayId();
            log(logPath, "OPEN display=" + displayId + " flags=" + flagsUsed + " size=" + w + "x" + h + " pkg=" + packageName);
            // 先起预览生产者：持续消费帧并编码最新 JPEG（OPEN 等待期间就开始出首帧）
            startProducer();

            String launch = launch(packageName, comp);
            if (launch != null) {
                safeClose("launch-fail");
                return "ERR " + launch;
            }
            // 等**有内容**的首帧 + 进程存活（最多 15s）：没有画面/进程已崩溃就如实失败，不冒充成功。
            // 2026-11-01 真机：虚拟屏刚建好时先到的几帧是系统底色（纯 #1f1f1f），
            // 不区分就会把"灰屏"当首屏截图/聊天卡预览发出去。
            // 注意：生产者线程是 ImageReader 的唯一消费者（并发 acquire 会原生崩溃），
            // 这里只读 lastFrame，不再自己 acquire。
            long start = System.currentTimeMillis();
            boolean sawFrame = false;
            boolean sawContent = false;
            while (System.currentTimeMillis() - start < 15_000) {
                synchronized (frameLock) {
                    Bitmap bmp = lastFrame;
                    if (bmp != null && !bmp.isRecycled()) {
                        sawFrame = true;
                        if (!looksBlank(bmp)) sawContent = true;
                    }
                }
                if (sawContent && alive()) break;
                Thread.sleep(100);
            }
            if (!alive()) {
                safeClose("crash-on-open");
                return "ERR 目标 App 启动后在虚拟屏上崩溃/退出（原生崩溃或拒绝在副屏运行）";
            }
            if (!sawFrame) {
                warning = "已上虚拟屏但 15s 内没有产出画面（App 可能不渲染或启动太慢）";
            } else if (!sawContent) {
                warning = "已上虚拟屏但画面还是系统底色（App 可能还在加载）";
            }
            return "OK " + displayId;
        } catch (Throwable t) {
            safeClose("open-exception");
            return "ERR 打开失败：" + t;
        }
    }

    private String launch(String packageName, String comp) {
        String target = comp;
        if (target.isEmpty()) {
            String resolved = resolveLauncher(packageName);
            if (resolved != null) target = resolved;
        }
        // 启动前冷启动：避免 am start --display 把 intent 投给别的显示器上的旧实例
        exec("am force-stop " + packageName, 10_000);
        try { Thread.sleep(200); } catch (Throwable ignored) { }
        String cmd = target.isEmpty()
                ? "am start --display " + displayId + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " + packageName
                : "am start --display " + displayId + " -n " + target;
        String out = exec(cmd, 20_000);
        if (!out.contains("Starting: Intent") && !out.contains("Warning: Activity not started")) {
            return "把 " + packageName + " 启动到虚拟屏失败：" + firstLine(out);
        }
        return null;
    }

    private String resolveLauncher(String packageName) {
        try {
            Context app = ctx.createPackageContext(packageName, 0);
            android.content.Intent i = app.getPackageManager().getLaunchIntentForPackage(packageName);
            if (i != null && i.getComponent() != null) {
                return i.getComponent().getPackageName() + "/" + i.getComponent().getClassName();
            }
        } catch (Throwable ignored) { }
        return null;
    }

    // ── 预览生产者线程（2026-11-01 帧率优化核心）─────────────────────────────────
    // 真机实测：虚拟屏本身能产出 ~90fps，但"请求→转换→编码→返回"的串行往返只有 ~12fps。
    // 改成后台线程持续消费帧并编码最新 JPEG，客户端请求只拿缓存（几乎零延迟）→ 目标 25-30fps。
    private final Object producerLock = new Object();
    private Thread producerThread;
    private volatile boolean producerRun;
    private volatile int previewMaxW = 480;
    private volatile int previewQuality = 70;
    private volatile byte[] latestJpeg;
    private volatile long latestJpegSeq = -1;
    private volatile long latestJpegAt;

    private void startProducer() {
        synchronized (producerLock) {
            if (producerRun) return;
            producerRun = true;
            producerThread = new Thread(this::producerLoop, "kai-preview-producer");
            producerThread.setDaemon(true);
            producerThread.start();
        }
    }

    private void stopProducer() {
        Thread t;
        synchronized (producerLock) {
            producerRun = false;
            t = producerThread;
            producerThread = null;
        }
        if (t != null) {
            try { t.join(600); } catch (Throwable ignored) { }
        }
        latestJpeg = null;
        latestJpegSeq = -1;
        latestJpegAt = 0;
    }

    private void producerLoop() {
        long statAt = System.currentTimeMillis();
        long statCount = 0;
        long statMs = 0;
        while (producerRun) {
            ImageReader r = reader;
            if (r == null) {
                try { Thread.sleep(5); } catch (Throwable ignored) { }
                continue;
            }
            // 生产者是 ImageReader 的**唯一消费者**：直接 acquire，没新帧就睡一下（不重复编码同一帧）。
            Image img = null;
            try {
                img = r.acquireLatestImage();
            } catch (Throwable ignored) {
            }
            if (img == null) {
                try { Thread.sleep(2); } catch (Throwable ignored) { }
                continue;
            }
            Bitmap full = null;
            try {
                full = imageToBitmap(img);
            } catch (Throwable t) {
                log(logPath, "PRODUCER_BITMAP_ERR " + t);
            } finally {
                try { img.close(); } catch (Throwable ignored) { }
            }
            if (full == null) continue;
            synchronized (frameLock) {
                Bitmap old = lastFrame;
                lastFrame = full;
                if (old != null && old != full && !old.isRecycled()) old.recycle();
                frames++;
            }
            long t0 = System.currentTimeMillis();
            synchronized (frameLock) {
                byte[] jpeg = encodeJpegLocked(lastFrame, previewMaxW, previewQuality);
                if (jpeg != null) {
                    latestJpeg = jpeg;
                    latestJpegSeq = frames;
                    latestJpegAt = System.currentTimeMillis();
                }
            }
            statCount++;
            statMs += System.currentTimeMillis() - t0;
            long now = System.currentTimeMillis();
            if (now - statAt >= 3_000) {
                log(logPath, "PREVIEW_STAT encoded=" + statCount + " avg_ms="
                        + (statCount == 0 ? 0 : statMs / statCount) + " fps="
                        + String.format(java.util.Locale.US, "%.1f", statCount * 1000.0 / Math.max(1, now - statAt))
                        + " seq=" + frames + " size=" + (latestJpeg == null ? 0 : latestJpeg.length));
                statAt = now;
                statCount = 0;
                statMs = 0;
            }
        }
    }

    /** RGBA_8888 Image → Bitmap（去掉 rowStride padding），不 close image（由调用方 close）。 */
    private static Bitmap imageToBitmap(Image img) {
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int w = img.getWidth();
        int h = img.getHeight();
        int pad = rowStride - pixelStride * w;
        Bitmap padded = Bitmap.createBitmap(w + pad / pixelStride, h, Bitmap.Config.ARGB_8888);
        padded.copyPixelsFromBuffer(buf);
        if (pad == 0) return padded;
        Bitmap cropped = Bitmap.createBitmap(padded, 0, 0, w, h);
        padded.recycle();
        return cropped;
    }

    /** 调用方必须持有 [frameLock]。 */
    private static byte[] encodeJpegLocked(Bitmap bmp, int maxW, int quality) {
        if (bmp == null || bmp.isRecycled()) return null;
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            Bitmap scaled = bmp;
            if (maxW > 0 && w > maxW) {
                int nw = maxW;
                int nh = Math.max(1, h * maxW / w);
                scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, Math.max(10, Math.min(100, quality)), bos);
            if (scaled != bmp) scaled.recycle();
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 预览帧（同步兜底路径；正常由生产者线程缓存，见 [producerLoop]）。
     */
    private byte[] captureJpeg(int maxW, int quality) {
        long t0 = System.currentTimeMillis();
        ImageReader r = reader;
        boolean gotNew = false;
        if (r != null) {
            Image img = null;
            try {
                img = r.acquireLatestImage();
            } catch (Throwable ignored) {
            }
            if (img != null) {
                try {
                    int iw = img.getWidth();
                    int ih = img.getHeight();
                    Image.Plane plane = img.getPlanes()[0];
                    ByteBuffer buf = plane.getBuffer();
                    int pixelStride = plane.getPixelStride();
                    int rowStride = plane.getRowStride();
                    int pad = rowStride - pixelStride * iw;
                    Bitmap padded = Bitmap.createBitmap(iw + pad / pixelStride, ih, Bitmap.Config.ARGB_8888);
                    padded.copyPixelsFromBuffer(buf);
                    Bitmap full = padded;
                    if (pad != 0) {
                        full = Bitmap.createBitmap(padded, 0, 0, iw, ih);
                        padded.recycle();
                    }
                    synchronized (frameLock) {
                        Bitmap old = lastFrame;
                        lastFrame = full;
                        if (old != null && old != full && !old.isRecycled()) old.recycle();
                    }
                    frames++;
                    gotNew = true;
                } catch (Throwable t) {
                    log(logPath, "JPEG_BITMAP_ERR " + t);
                } finally {
                    try { img.close(); } catch (Throwable ignored) { }
                }
            }
        }
        Bitmap bmp = lastFrame;
        if (bmp == null) return null;
        if (!gotNew) {
            byte[] c = cachedJpeg;
            if (c != null && cachedJpegWidth == maxW && cachedJpegQuality == quality) return c;
        }
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            Bitmap scaled = bmp;
            if (maxW > 0 && w > maxW) {
                int nw = maxW;
                int nh = Math.max(1, h * maxW / w);
                scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, Math.max(10, Math.min(100, quality)), bos);
            if (scaled != bmp) scaled.recycle();
            byte[] out = bos.toByteArray();
            cachedJpeg = out;
            cachedJpegAt = System.currentTimeMillis();
            cachedJpegWidth = maxW;
            cachedJpegQuality = quality;
            jpegCount++;
            jpegMs += System.currentTimeMillis() - t0;
            if (jpegCount % 60 == 0) {
                log(logPath, "JPEG_STAT count=" + jpegCount + " avg_ms=" + (jpegMs / 60)
                        + " frames=" + frames + " size=" + out.length);
                jpegMs = 0;
            }
            return out;
        } catch (Throwable t) {
            log(logPath, "JPEG_ERR " + t);
            return null;
        }
    }

    private byte[] capturePng() {
        long deadline = System.currentTimeMillis() + 800;
        while (true) {
            synchronized (frameLock) {
                Bitmap bmp = lastFrame;
                boolean hasContent = bmp != null && !bmp.isRecycled() && !looksBlank(bmp);
                if (hasContent || System.currentTimeMillis() >= deadline) {
                    if (bmp == null || bmp.isRecycled()) return null;
                    try {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
                        return bos.toByteArray();
                    } catch (Throwable t) {
                        return null;
                    }
                }
            }
            try { Thread.sleep(60); } catch (Throwable ignored) { }
        }
    }

    /** 截图/预览前最多再等 [timeoutMs] 等一帧有内容的画面（避免把系统底色当画面）。 */
    private Bitmap waitForContentOr(int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Bitmap bmp = currentBitmap();
        while (System.currentTimeMillis() < deadline) {
            if (bmp != null && !looksBlank(bmp)) return bmp;
            try { Thread.sleep(100); } catch (Throwable ignored) { }
            bmp = currentBitmap();
        }
        return bmp;
    }

    /** 粗判"是不是系统底色/纯色"：采样网格上几乎没有颜色差异且亮度方差极小 → 视为空白。 */
    private static boolean looksBlank(Bitmap bmp) {
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int colorful = 0;
            int minL = 255;
            int maxL = 0;
            int samples = 0;
            for (int gy = 0; gy < 24; gy++) {
                for (int gx = 0; gx < 24; gx++) {
                    int x = Math.max(0, Math.min(w - 1, gx * w / 24));
                    int y = Math.max(0, Math.min(h - 1, gy * h / 24));
                    int c = bmp.getPixel(x, y);
                    int r = (c >> 16) & 0xff;
                    int g = (c >> 8) & 0xff;
                    int b = c & 0xff;
                    int mx = Math.max(r, Math.max(g, b));
                    int mn = Math.min(r, Math.min(g, b));
                    if (mx - mn > 20) colorful++;
                    int l = (r + g + b) / 3;
                    if (l < minL) minL = l;
                    if (l > maxL) maxL = l;
                    samples++;
                }
            }
            return colorful * 100 / samples < 1 && (maxL - minL) < 10;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 取"当前画面"：有新的 Image 就转 Bitmap 并更新缓存；没有新帧（画面静止/游戏暂停渲染）返回上一帧。
     * 2026-11-01 真机：Vulkan 游戏开局后可能长时间静止渲染（只在画面变化时出帧），
     * 只取新帧会导致截图/预览一直 NOFRAME —— 必须缓存最后一帧。
     * 注意：调用方不拥有返回的 Bitmap，**不要 recycle**。
     */
    private Bitmap currentBitmap() {
        ImageReader r = reader;
        if (r == null) return lastFrame;
        Image img = null;
        try {
            img = r.acquireLatestImage();
        } catch (Throwable ignored) { }
        if (img == null) return lastFrame;
        try {
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int w = img.getWidth();
            int h = img.getHeight();
            int pad = rowStride - pixelStride * w;
            Bitmap bmp = Bitmap.createBitmap(w + pad / pixelStride, h, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(buf);
            Bitmap fresh = bmp;
            if (pad != 0) {
                fresh = Bitmap.createBitmap(bmp, 0, 0, w, h);
                bmp.recycle();
            }
            synchronized (frameLock) {
                Bitmap old = lastFrame;
                lastFrame = fresh;
                if (old != null && old != fresh && !old.isRecycled()) old.recycle();
            }
            frames++;
            return lastFrame;
        } catch (Throwable t) {
            log(logPath, "BITMAP_ERR " + t);
            return lastFrame;
        } finally {
            try { img.close(); } catch (Throwable ignored) { }
        }
    }

    private String execInput(String args) {
        if (displayId < 0) return "ERR 虚拟屏还没打开";
        String out = exec("input -d " + displayId + " " + args, 12_000);
        if (out.trim().isEmpty() || !out.toLowerCase().contains("exception")) return "OK";
        return "ERR " + firstLine(out);
    }

    /**
     * 生产速率探针（2026-11-01 调帧率用）：在 ms 内以最大速率 acquireLatestImage，
     * 统计"虚拟屏到底产出多少新帧"，据此判断瓶颈在显示合成还是预览传输/编码。
     */
    private String probeFrames(int ms) {
        ImageReader r = reader;
        if (r == null) return "ERR 虚拟屏还没打开";
        long start = System.currentTimeMillis();
        int count = 0;
        while (System.currentTimeMillis() - start < ms) {
            Image img = null;
            try {
                img = r.acquireLatestImage();
            } catch (Throwable ignored) {
            }
            if (img != null) {
                count++;
                frames++;
                try { img.close(); } catch (Throwable ignored) { }
            } else {
                try { Thread.sleep(3); } catch (Throwable ignored) { }
            }
        }
        long elapsed = Math.max(1, System.currentTimeMillis() - start);
        return "PROBE frames=" + count + " ms=" + elapsed + " fps="
                + String.format(java.util.Locale.US, "%.1f", count * 1000.0 / elapsed);
    }

    private String statusLine() {
        return "STATUS display=" + displayId + " pkg=" + pkg + " alive=" + (alive() ? 1 : 0)
                + " frames=" + frames + " flags=" + flagsUsed + " warning=" + (warning.isEmpty() ? "-" : warning.replace(' ', '_'));
    }

    private boolean alive() {
        if (pkg == null || pkg.isEmpty()) return false;
        String out = exec("pidof " + pkg, 5_000).trim();
        return !out.isEmpty();
    }

    private String safeClose(String reason) {
        StringBuilder sb = new StringBuilder();
        try {
            if (!pkg.isEmpty()) {
                exec("am force-stop " + pkg, 10_000);
                sb.append("已停止 ").append(pkg).append("；");
            }
        } catch (Throwable ignored) { }
        closeInternal();
        log(logPath, "CLOSE reason=" + reason + " msg=" + sb);
        return sb.length() == 0 ? "虚拟屏已释放" : sb + "虚拟屏已释放";
    }

    private void closeInternal() {
        stopProducer();
        try { if (vd != null) vd.release(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        synchronized (frameLock) {
            Bitmap f = lastFrame;
            lastFrame = null;
            if (f != null && !f.isRecycled()) f.recycle();
        }
        cachedJpeg = null;
        cachedJpegAt = 0;
        vd = null;
        reader = null;
        displayId = -1;
        pkg = "";
        component = "";
        frames = 0;
        warning = "";
    }

    private String exec(String cmd, long timeoutMs) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            BufferedReader er = new BufferedReader(new InputStreamReader(p.getErrorStream()));
            StringBuilder sb = new StringBuilder();
            String l;
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                while ((l = br.readLine()) != null) sb.append(l).append('\n');
                while ((l = er.readLine()) != null) sb.append(l).append('\n');
                try {
                    if (p.waitFor() == 0) break;
                } catch (InterruptedException ignored) { }
                if (!p.isAlive()) break;
                Thread.sleep(30);
            }
            try { p.destroy(); } catch (Throwable ignored) { }
            return sb.toString();
        } catch (Throwable t) {
            return "EXEC_ERR " + t;
        }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Throwable t) { return def; }
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        String line = i >= 0 ? s.substring(0, i) : s;
        return line.length() > 300 ? line.substring(0, 300) : line;
    }

    private static void sendLine(BufferedOutputStream out, String line) throws Exception {
        out.write((line + "\n").getBytes("UTF-8"));
        out.flush();
    }

    private static void log(String path, String msg) {
        try {
            FileOutputStream fos = new FileOutputStream(new File(path), true);
            fos.write((System.currentTimeMillis() + " " + msg + "\n").getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) { }
    }
}
