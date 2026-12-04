package com.mobileagent.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.UUID

/**
 * 内置浏览器的**全屏宿主**（Agent 与用户共用同一个 WebView）。
 *
 * 2026-10-29 用户需求改造：WebView 的所有权从本 Activity 移到 [BrowserSession]。
 * 平时页面挂在聊天里的内联预览卡上（不跳全屏）；用户点「全屏」才进入本界面，
 * 进来时把**同一个 WebView** 从聊天卡容器移到这里（页面不重新加载、登录态不丢）；
 * 返回时再把 WebView 还给会话（聊天卡继续显示），并保留页面状态。
 *
 * 2026-11-12 第二批（对标 Operit，用户要求）补三件用户可感知的能力：
 * - **标签页**：多标签条，切换标签 = 在同一个 WebView 里加载该标签地址
 *   （不做多 WebView 常驻——手机上内存吃不消）；标签持久化，退出重进还在。
 * - **书签**：☆ 收藏当前页 / 列表点开 / 长按管理删除，持久化。
 * - **下载**：WebView 下载走系统 DownloadManager，存到 App 自己的下载目录
 *   （任何 Android 版本都不需要存储权限），并在「下载」里留记录、可点开。
 *
 * 设计约束：
 * - 只允许 http/https 进 WebView（非网页 scheme 拦截并提示）；
 * - 允许 file://（用户要求内置浏览器能渲染本地生成的 HTML）；
 * - WebView 的创建/配置/回调和聊天卡完全一致，统一在 [BrowserSession.configure]。
 */
class BrowserActivity : Activity() {

    companion object {
        const val EXTRA_URL = "extra_url"
    }

    private var webView: WebView? = null
    private lateinit var webHost: FrameLayout
    private lateinit var urlBar: EditText
    private lateinit var titleBar: TextView
    private lateinit var progressBar: ProgressBar

    // ---- 2026-11-12 标签 / 书签 / 下载 ----
    private lateinit var tabStrip: LinearLayout
    private lateinit var tabsScroll: HorizontalScrollView
    private lateinit var bookmarkBtn: TextView
    private var tabs: List<BrowserStore.Tab> = emptyList()
    private var activeTabId: String = ""
    private var bookmarks: List<BrowserStore.Bookmark> = emptyList()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bookmarks = BrowserStore.bookmarks(this)
        tabs = BrowserStore.tabs(this)
        if (tabs.isEmpty()) {
            tabs = listOf(BrowserStore.Tab(newId(), "", "", System.currentTimeMillis()))
        }
        activeTabId = tabs.last().id

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            // 2026-11-12：加了标签条后，顶部内容会顶到状态栏下面（真机截图复现）。
            // 这里显式让出状态栏高度，避免"新建标签 +"被信号/电量图标压住。
            val statusBar = resources.getIdentifier("status_bar_height", "dimen", "android")
                .takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: 0
            setPadding(0, statusBar, 0, 0)
        }

        // ---------- 标签条（多标签时才显示） ----------
        tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabStrip)
        }
        val tabBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabBarRow.addView(
            tabsScroll,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        tabBarRow.addView(toolbarText("＋", 18f) { openNewTab() })

        // ---------- 地址栏 ----------
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 8, 12, 4)
        }
        val backBtn = toolbarText("‹", 26f) {
            val wv = webView
            if (wv != null && wv.canGoBack()) wv.goBack() else finish()
        }
        urlBar = EditText(this).apply {
            hint = "输入网址"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val goBtn = toolbarText("打开", 15f) { loadValidated(urlBar.text.toString()) }
        bookmarkBtn = toolbarText("☆", 20f) { toggleBookmark() }
        val listBtn = toolbarText("≡", 20f) { showMenu() }
        val closeBtn = toolbarText("✕", 18f) { finish() }
        toolbar.addView(backBtn)
        toolbar.addView(urlBar)
        toolbar.addView(goBtn)
        toolbar.addView(bookmarkBtn)
        toolbar.addView(listBtn)
        toolbar.addView(closeBtn)

        titleBar = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.GRAY)
            setSingleLine(true)
            setPadding(16, 0, 16, 6)
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        webHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        root.addView(tabBarRow)
        root.addView(toolbar)
        root.addView(titleBar)
        root.addView(progressBar)
        root.addView(webHost)
        setContentView(root)

        // 状态栏：主题里是透明（主界面由 Compose 自己画），普通 Activity 不处理的话
        // 会变成"白底 + 白色图标"→ 时间/信号全看不见。这里显式给白底 + 深色图标。
        runCatching {
            window.statusBarColor = Color.WHITE
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                window.insetsController?.setSystemBarsAppearance(
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                )
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility =
                    window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
        }

        // 全屏宿主接管会话里的 WebView（从聊天卡 reparent 过来；页面不重载）
        BrowserSession.setHostCallbacks(object : BrowserSession.HostCallbacks {
            override fun onTitle(title: String) {
                titleBar.text = title
                updateActiveTab(title = title)
            }

            override fun onUrl(url: String) {
                urlBar.setText(url)
                updateActiveTab(url = url)
                refreshBookmarkIcon()
            }

            override fun onProgress(progress: Int) {
                progressBar.progress = progress
                progressBar.visibility = if (progress in 1..99) View.VISIBLE else View.GONE
            }
        })
        BrowserSession.setFullscreenActive(true)
        BrowserSession.setCloseRequester { finish() }

        val problem = BrowserSession.ensureHostNow(this)
        if (problem != null) {
            titleBar.text = problem
        } else {
            webView = BrowserSession.hostOrNull()
            BrowserSession.attachToContainer(webHost)
            // 下载监听：WebView 拦截到下载时交给系统 DownloadManager（幂等，每次进入挂一次）
            webView?.setDownloadListener { url, _, contentDisposition, mimeType, contentLength ->
                enqueueDownload(url, contentDisposition, mimeType, contentLength)
            }
            // 进入全屏时把地址栏/标题同步成当前页面（会话里可能早已有页面）
            BrowserSession.hostOrNull()?.let { wv ->
                if (!wv.url.isNullOrBlank()) urlBar.setText(wv.url)
                if (!wv.title.isNullOrBlank()) titleBar.text = wv.title
            }
        }

        // 只有"显式带地址但地址非法"才关闭；工具调用拉起界面时是不带 URL 的。
        val initial = intent.getStringExtra(EXTRA_URL)
        if (!initial.isNullOrBlank()) loadValidated(initial)

        renderTabs()
        refreshBookmarkIcon()
    }

    // ---------------------------------------------------------------- 标签页

    private fun newId(): String = UUID.randomUUID().toString().take(8)

    private fun openNewTab() {
        val tab = BrowserStore.Tab(newId(), "", "", System.currentTimeMillis())
        tabs = BrowserStore.upsertTab(tabs, tab)
        activeTabId = tab.id
        BrowserStore.saveTabs(this, tabs)
        renderTabs()
        urlBar.setText("")
        titleBar.text = "新标签页"
        refreshBookmarkIcon()
    }

    private fun switchTab(tab: BrowserStore.Tab) {
        activeTabId = tab.id
        renderTabs()
        refreshBookmarkIcon()
        if (tab.url.isNotBlank()) {
            loadValidated(tab.url)
        } else {
            urlBar.setText("")
            titleBar.text = "新标签页"
        }
    }

    private fun closeTab(tab: BrowserStore.Tab) {
        val next = BrowserStore.tabAfterClose(tabs, tab.id)
        tabs = BrowserStore.closeTab(tabs, tab.id)
        if (tabs.isEmpty()) {
            // 最后一个标签关掉 → 直接退出全屏（聊天卡里的页面还在）
            BrowserStore.saveTabs(this, emptyList())
            finish()
            return
        }
        BrowserStore.saveTabs(this, tabs)
        if (tab.id == activeTabId) {
            next?.let { switchTab(it) }
        }
        renderTabs()
    }

    private fun updateActiveTab(url: String? = null, title: String? = null) {
        if (activeTabId.isEmpty()) return
        val current = tabs.firstOrNull { it.id == activeTabId } ?: return
        val next = current.copy(
            url = url?.takeIf { it.isNotBlank() } ?: current.url,
            title = title?.takeIf { it.isNotBlank() } ?: current.title,
        )
        if (next == current) return
        tabs = tabs.map { if (it.id == activeTabId) next else it }
        BrowserStore.saveTabs(this, tabs)
        renderTabs()
    }

    private fun renderTabs() {
        tabStrip.removeAllViews()
        val showTabs = tabs.size > 1
        tabsScroll.visibility = if (showTabs) View.VISIBLE else View.GONE
        if (!showTabs) return
        tabs.forEach { tab ->
            val active = tab.id == activeTabId
            val label = tab.title.ifBlank {
                val host = runCatching { Uri.parse(tab.url).host }.getOrNull()
                if (host.isNullOrBlank()) "新标签" else host
            }.take(12)
            val chip = TextView(this).apply {
                text = if (active) "● $label" else label
                textSize = 12f
                setPadding(18, 10, 18, 10)
                setTextColor(if (active) Color.BLACK else Color.DKGRAY)
                setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                setBackgroundColor(if (active) 0xFFEFEFEF.toInt() else Color.TRANSPARENT)
                isClickable = true
                setOnClickListener { switchTab(tab) }
                setOnLongClickListener {
                    AlertDialog.Builder(this@BrowserActivity)
                        .setTitle(label)
                        .setItems(arrayOf("关闭该标签")) { _, _ -> closeTab(tab) }
                        .show()
                    true
                }
            }
            tabStrip.addView(chip)
        }
    }

    // ---------------------------------------------------------------- 菜单

    private fun showMenu() {
        AlertDialog.Builder(this)
            .setTitle("浏览器")
            .setItems(
                arrayOf(
                    "书签（${bookmarks.size}）",
                    "下载记录（${BrowserStore.downloads(this).size}）",
                    "新标签页",
                ),
            ) { _, which ->
                when (which) {
                    0 -> showBookmarks()
                    1 -> showDownloads()
                    2 -> openNewTab()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---------------------------------------------------------------- 书签

    private fun toggleBookmark() {
        val wv = webView ?: BrowserSession.hostOrNull() ?: return
        val url = wv.url ?: return
        if (!BookmarkRules.isBookmarkable(url)) {
            Toast.makeText(this, "这个页面不能收藏（只支持网页地址）", Toast.LENGTH_SHORT).show()
            return
        }
        if (BrowserStore.isBookmarked(bookmarks, url)) {
            bookmarks = BrowserStore.removeBookmark(bookmarks, url)
            BrowserStore.saveBookmarks(this, bookmarks)
            Toast.makeText(this, "已取消收藏", Toast.LENGTH_SHORT).show()
        } else {
            val (next, added) = BrowserStore.addBookmark(
                bookmarks, url, wv.title.orEmpty(), System.currentTimeMillis(),
            )
            bookmarks = next
            if (added) BrowserStore.saveBookmarks(this, bookmarks)
            Toast.makeText(this, if (added) "已收藏" else "已经收藏过了", Toast.LENGTH_SHORT).show()
        }
        refreshBookmarkIcon()
    }

    private fun refreshBookmarkIcon() {
        val url = webView?.url ?: BrowserSession.hostOrNull()?.url
        bookmarkBtn.text = if (BrowserStore.isBookmarked(bookmarks, url)) "★" else "☆"
    }

    private fun showBookmarks() {
        if (bookmarks.isEmpty()) {
            Toast.makeText(this, "还没有书签：在上方点 ☆ 收藏当前页", Toast.LENGTH_LONG).show()
            return
        }
        val items = bookmarks.asReversed()
        val labels = items.map { bm ->
            (bm.title.ifBlank { bm.url }).take(40) + "\n" + bm.url.take(60)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("书签（${bookmarks.size}）")
            .setItems(labels) { _, which ->
                items.getOrNull(which)?.let { bm ->
                    loadValidated(bm.url)
                    updateActiveTab(url = bm.url, title = bm.title)
                }
            }
            .setNeutralButton("删除…") { _, _ -> showBookmarkManager() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showBookmarkManager() {
        val items = bookmarks.asReversed()
        if (items.isEmpty()) return
        val labels = items.map { (it.title.ifBlank { it.url }).take(40) + "\n" + it.url.take(60) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("点一条删除")
            .setItems(labels) { _, which ->
                val bm = items.getOrNull(which) ?: return@setItems
                bookmarks = BrowserStore.removeBookmark(bookmarks, bm.url)
                BrowserStore.saveBookmarks(this, bookmarks)
                refreshBookmarkIcon()
                Toast.makeText(this, "已删除书签", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---------------------------------------------------------------- 下载

    private fun enqueueDownload(
        url: String,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long,
    ) {
        val safeUrl = BrowserUrl.complete(url) ?: url
        if (!safeUrl.startsWith("http://") && !safeUrl.startsWith("https://")) {
            Toast.makeText(this, "这个链接不能下载", Toast.LENGTH_SHORT).show()
            return
        }
        val name = runCatching {
            URLUtil.guessFileName(safeUrl, contentDisposition, mimeType)
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: BrowserStore.fileNameFromUrl(safeUrl)

        runCatching {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val req = DownloadManager.Request(Uri.parse(safeUrl)).apply {
                setTitle(name)
                setDescription("来自 KAI 内置浏览器")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                @Suppress("DEPRECATION")
                allowScanningByMediaScanner()
                // 公共 Download 目录：DownloadProvider 有写权限，用户也能在文件管理器里找到。
                // 不能写 App 的 external-files 目录 —— DownloadProvider 建不出父目录（真机已验证）。
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                // 带上页面 Cookie（很多站点的下载链接需要登录态）
                val cookie = runCatching { CookieManager.getInstance().getCookie(safeUrl) }.getOrNull()
                if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
            }
            val id = dm.enqueue(req)
            val guessedPath = File(BrowserStore.downloadDir(this), name).absolutePath
            // 后台等下载真正结束再落记录。
            // 2026-11-12 真机踩到：入队后立刻 query，状态还是 PENDING/RUNNING，
            // 记录里就被写成 ok=false（看起来像失败，其实只是查早了）。
            Thread {
                var ok = false
                var localPath = guessedPath
                var error = ""
                repeat(120) { attempt ->
                    var done = false
                    runCatching {
                        val q = DownloadManager.Query().setFilterById(id)
                        dm.query(q)?.use { c ->
                            if (c.moveToFirst()) {
                                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                                when (status) {
                                    DownloadManager.STATUS_SUCCESSFUL -> {
                                        ok = true
                                        done = true
                                        val local = c.getString(
                                            c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI),
                                        )
                                        if (!local.isNullOrBlank()) localPath = local.removePrefix("file://")
                                    }
                                    DownloadManager.STATUS_FAILED -> {
                                        done = true
                                        error = "下载失败（系统下载器返回失败）"
                                    }
                                    else -> Unit // PENDING / RUNNING：继续等
                                }
                            } else {
                                done = true
                                error = "下载任务丢失"
                            }
                        }
                    }
                    if (done) return@repeat
                    if (attempt == 119) {
                        error = "下载超时"
                        return@repeat
                    }
                    Thread.sleep(1000)
                }
                val list = BrowserStore.addDownload(
                    BrowserStore.downloads(this),
                    BrowserStore.DownloadRecord(
                        url = safeUrl,
                        fileName = name,
                        path = localPath,
                        bytes = contentLength.coerceAtLeast(0),
                        ok = ok,
                        error = error,
                        createdAt = System.currentTimeMillis(),
                    ),
                )
                BrowserStore.saveDownloads(this, list)
            }.start()
            Toast.makeText(this, "已开始下载：$name", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "下载失败：${it.message ?: "未知原因"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showDownloads() {
        val list = BrowserStore.downloads(this).asReversed()
        if (list.isEmpty()) {
            Toast.makeText(this, "还没有下载记录", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { d ->
            (if (d.ok) "✓ " else "✗ ") + d.fileName + "\n" + d.path.take(60)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("下载（${list.size}）")
            .setItems(labels) { _, which -> list.getOrNull(which)?.let { openLocalFile(it.path) } }
            .setNeutralButton("下载目录") { _, _ ->
                Toast.makeText(
                    this,
                    "文件在：${BrowserStore.downloadDir(this)}",
                    Toast.LENGTH_LONG,
                ).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun openLocalFile(path: String) {
        if (path.isBlank()) {
            Toast.makeText(this, "记录里没有本地路径", Toast.LENGTH_SHORT).show()
            return
        }
        val f = File(path)
        if (!f.isFile) {
            Toast.makeText(this, "文件不存在（可能已被删除）：$path", Toast.LENGTH_LONG).show()
            return
        }
        runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", f,
            )
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, contentResolver.getType(uri) ?: "*/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
            )
        }.onFailure {
            Toast.makeText(this, "打不开这个文件：$path", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- 其它

    private fun toolbarText(label: String, size: Float, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = size
            setPadding(16, 8, 16, 8)
            isClickable = true
            setOnClickListener { onClick() }
        }

    /** 地址栏/工具入口统一规整：无协议按本机/内网补 http、其它补 https；非网页 scheme 拒绝。 */
    fun loadValidated(raw: String): Boolean {
        val url = BrowserUrl.complete(raw) ?: run {
            titleBar.text = "地址不对：请输入网页地址（如 127.0.0.1:8080 或 https://example.com）"
            return false
        }
        urlBar.setText(url)
        val wv = webView ?: BrowserSession.hostOrNull()
        if (wv == null) {
            titleBar.text = "浏览器还没准备好，请稍后重试"
            return false
        }
        wv.loadUrl(url)
        updateActiveTab(url = url)
        refreshBookmarkIcon()
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_URL)?.let { loadValidated(it) }
    }

    override fun onDestroy() {
        // 只交还宿主，**不销毁 WebView**：回到聊天后预览卡继续显示同一页面。
        BrowserSession.setHostCallbacks(null)
        BrowserSession.setCloseRequester(null)
        // 2026-10-30 顺序很重要：先把 WebView 从即将销毁的 Activity 摘下（此时仍标记 fullscreen），
        // 再通知"全屏结束" → 聊天卡收到状态变化后重新挂载；反过来会白屏（真机复现）。
        BrowserSession.detachFromWindow()
        BrowserSession.setFullscreenActive(false)
        webView = null
        super.onDestroy()
    }
}

/** 书签规则（纯逻辑，便于单测）：只收藏网页地址，不收藏 about:blank / file:// / data:。 */
object BookmarkRules {
    fun isBookmarkable(url: String?): Boolean {
        val u = url?.trim().orEmpty()
        return u.startsWith("http://") || u.startsWith("https://")
    }
}
