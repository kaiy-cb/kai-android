package com.mobileagent.ui.chat

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// 围栏标记用转义写法，避免源码里出现连续反引号带来的可读性问题
private const val FENCE = "\u0060\u0060\u0060"

private val ORDERED_ITEM = Regex("""^(\d{1,3})\.\s+(.*)$""")
private val LINK = Regex("""\[([^\]]+)\]\(([^)\s]+)\)""")
private val BOLD = Regex("""\*\*(.+?)\*\*""")
private val STRIKE = Regex("""~~(.+?)~~""")
private val ITALIC_STAR = Regex("""\*(?!\s)(.+?)(?<!\s)\*""")
private val ITALIC_UNDER = Regex("""_(?!\s)(.+?)(?<!\s)_""")
private val CODE_SPAN = Regex("\u0060([^\u0060]+)\u0060")
private val IMAGE_BLOCK = Regex("""^!\[([^\]]*)\]\(([^)\s]+)\)\s*$""")

/** 块级元素。解析与渲染都是纯数据驱动，遇到任何畸形输入都只是降级成普通段落。 */
internal sealed interface MdBlock {
    data class Paragraph(val text: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    data class BulletItem(val text: String) : MdBlock
    data class OrderedItem(val number: String, val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data object Divider : MdBlock
    data class CodeBlock(val language: String?, val code: String) : MdBlock

    /** GFM 表格：header 一行 + 若干数据行（单元格已 trim，去掉首尾竖线）。 */
    data class Table(val header: List<String>, val rows: List<List<String>>) : MdBlock

    /** 独占一行的图片：`![alt](src)`。src 可以是本地路径/`file://`/`data:`/http(s)。 */
    data class Image(val alt: String, val src: String) : MdBlock
}

/** 行内样式（可嵌套组合）。纯数据，便于单测。 */
internal data class InlineStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
)

/** 行内片段：文本 + 样式 + 可选链接地址。 */
internal data class InlineSpan(val text: String, val style: InlineStyle, val link: String? = null)

/**
 * 把 Markdown 文本渲染为 Compose UI。自实现的轻量解析，不依赖第三方库。
 * 支持：围栏代码块、#~### 标题、无序/有序列表、引用、水平线、GFM 表格、独占一行图片，
 * 以及行内粗体、斜体、删除线、行内代码、`[文字](链接)` 可点链接。
 */
@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = LocalTextStyle.current,
) {
    // 解析只在 text 变化时执行一次；行内 AnnotatedString 也逐块 remember（旧实现在
    // composition 里每块重跑 5 条正则，流式输出时每个 token 都重算一次——审计 P1-1）。
    val blocks = remember(text) { parseMarkdown(text) }
    val inlineCodeBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
    val linkColor = MaterialTheme.colorScheme.primary
    val uriHandler = LocalUriHandler.current
    val openLink: (String) -> Unit = remember(uriHandler) {
        { url: String ->
            runCatching { uriHandler.openUri(url) }
            Unit
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Paragraph -> MarkdownSelectionText(
                    text = remember(block.text, inlineCodeBg, linkColor) {
                        buildMarkdownText(block.text, inlineCodeBg, linkColor, openLink)
                    },
                    style = textStyle,
                )

                is MdBlock.Heading -> {
                    // 1/2/3 级标题分别用 titleMedium / titleSmall / labelLarge，统一加粗
                    val typography = when (block.level) {
                        1 -> MaterialTheme.typography.titleMedium
                        2 -> MaterialTheme.typography.titleSmall
                        else -> MaterialTheme.typography.labelLarge
                    }
                    MarkdownSelectionText(
                        text = remember(block.text, inlineCodeBg, linkColor) {
                            buildMarkdownText(block.text, inlineCodeBg, linkColor, openLink)
                        },
                        style = typography.copy(fontWeight = FontWeight.Bold),
                    )
                }

                is MdBlock.BulletItem -> ListItemRow(
                    prefix = "•",
                    prefixCenter = true,
                    text = remember(block.text, inlineCodeBg, linkColor) {
                        buildMarkdownText(block.text, inlineCodeBg, linkColor, openLink)
                    },
                    textStyle = textStyle,
                )

                is MdBlock.OrderedItem -> ListItemRow(
                    prefix = block.number,
                    prefixCenter = false,
                    text = remember(block.text, inlineCodeBg, linkColor) {
                        buildMarkdownText(block.text, inlineCodeBg, linkColor, openLink)
                    },
                    textStyle = textStyle,
                )

                is MdBlock.Quote -> {
                    // 左侧 3dp 竖线 + 淡化文字。IntrinsicSize.Min 让竖线高度等于文字高度
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Surface(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .padding(vertical = 1.dp),
                            color = MaterialTheme.colorScheme.outlineVariant,
                            shape = RoundedCornerShape(2.dp),
                        ) {}
                        Spacer(Modifier.width(8.dp))
                        MarkdownSelectionText(
                            text = remember(block.text, inlineCodeBg, linkColor) {
                                buildMarkdownText(block.text, inlineCodeBg, linkColor, openLink)
                            },
                            style = textStyle,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is MdBlock.Divider -> HorizontalDivider(
                    modifier = Modifier.padding(vertical = 2.dp),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                )

                is MdBlock.CodeBlock -> CodeBlockView(
                    language = block.language,
                    code = block.code,
                )

                is MdBlock.Table -> MarkdownTable(
                    block = block,
                    textStyle = textStyle,
                    inlineCodeBg = inlineCodeBg,
                    linkColor = linkColor,
                    openLink = openLink,
                )

                is MdBlock.Image -> MarkdownImage(alt = block.alt, src = block.src)
            }
        }
    }
}

/** 统一包一层可选中文本，避免每处重复写 SelectionContainer。 */
@Composable
private fun MarkdownSelectionText(
    text: AnnotatedString,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    modifier: Modifier = Modifier,
) {
    SelectionContainer(modifier = modifier) {
        Text(text = text, style = style, color = color)
    }
}

/** 列表行：左边固定宽度放前缀（• 居中 / 数字左对齐），右边正文占满剩余宽度。 */
@Composable
private fun ListItemRow(
    prefix: String,
    prefixCenter: Boolean,
    text: AnnotatedString,
    textStyle: TextStyle,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier.width(22.dp),
            contentAlignment = if (prefixCenter) Alignment.Center else Alignment.TopStart,
        ) {
            Text(
                text = prefix,
                style = textStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        MarkdownSelectionText(
            text = text,
            style = textStyle,
            modifier = Modifier.weight(1f),
        )
    }
}

/** GFM 表格：表头加粗 + 底色，行间细分割线；单元格定宽 + 横向滚动（列多时不撑破屏幕）。 */
@Composable
private fun MarkdownTable(
    block: MdBlock.Table,
    textStyle: TextStyle,
    inlineCodeBg: Color,
    linkColor: Color,
    openLink: (String) -> Unit,
) {
    val columns = maxOf(block.header.size, block.rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
        ) {
            TableRow(
                cells = block.header,
                columns = columns,
                textStyle = textStyle,
                header = true,
                inlineCodeBg = inlineCodeBg,
                linkColor = linkColor,
                openLink = openLink,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            block.rows.forEach { row ->
                TableRow(
                    cells = row,
                    columns = columns,
                    textStyle = textStyle,
                    header = false,
                    inlineCodeBg = inlineCodeBg,
                    linkColor = linkColor,
                    openLink = openLink,
                )
            }
        }
    }
}

@Composable
private fun TableRow(
    cells: List<String>,
    columns: Int,
    textStyle: TextStyle,
    header: Boolean,
    inlineCodeBg: Color,
    linkColor: Color,
    openLink: (String) -> Unit,
) {
    Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        for (i in 0 until columns) {
            val cell = cells.getOrNull(i).orEmpty()
            Box(modifier = Modifier.width(120.dp).padding(end = 8.dp)) {
                MarkdownSelectionText(
                    text = remember(cell, header, inlineCodeBg, linkColor) {
                        buildMarkdownText(cell, inlineCodeBg, linkColor, openLink)
                    },
                    style = textStyle.copy(
                        fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                )
            }
        }
    }
}

/** 图片解码状态：区分"加载中/成功/失败"，避免本地图片在解码完成前先闪一条"无法显示"。 */
private sealed interface ImageLoadState {
    data object Loading : ImageLoadState
    data class Ready(val bitmap: ImageBitmap) : ImageLoadState
    data object Failed : ImageLoadState
}

/** 独占一行图片：本地图片异步解码（加载中占位/失败提示）、点击全屏；http 图不加载，点开交给浏览器。 */
@Composable
private fun MarkdownImage(alt: String, src: String) {
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    var fullScreen by remember { mutableStateOf(false) }
    val isRemote = src.startsWith("http://") || src.startsWith("https://")
    // 网络图不下载（避免 UI 层隐式联网）：直接给"浏览器打开"卡片，也避免先闪一帧加载态
    if (isRemote) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { runCatching { uriHandler.openUri(src) } },
        ) {
            Text(
                "🖼 ${alt.ifBlank { src }}（点击在浏览器打开）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
        return
    }
    // 三态：加载中 / 已解码 / 失败。旧实现只有 bitmap==null 一个状态 → 解码完成前先走失败分支，
    // 每张图/每次滚回来都会闪一下"无法显示：路径"（审计 P1-4）。
    val loadState by produceState<ImageLoadState>(initialValue = ImageLoadState.Loading, key1 = src) {
        val bitmap = withContext(Dispatchers.IO) { decodeImagePathCached(src) }
        value = bitmap?.let { ImageLoadState.Ready(it) } ?: ImageLoadState.Failed
    }
    when (val state = loadState) {
        is ImageLoadState.Ready -> {
            Image(
                bitmap = state.bitmap,
                contentDescription = alt.ifBlank { "图片" },
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { fullScreen = true },
            )
            if (fullScreen) {
                Dialog(onDismissRequest = { fullScreen = false }) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black)
                            .clickable { fullScreen = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            bitmap = state.bitmap,
                            contentDescription = alt.ifBlank { "图片" },
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        is ImageLoadState.Loading -> {
            // 解码中：灰底 + 小转圈 + 文案；不显示错误态
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 88.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "图片加载中…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        is ImageLoadState.Failed -> if (isRemote) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { runCatching { uriHandler.openUri(src) } },
            ) {
                Text(
                    "🖼 ${alt.ifBlank { src }}（点击在浏览器打开）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
        } else {
            // 本地图片路径失效：给可复制的路径提示，别静默丢内容
            Text(
                "🖼 ${alt.ifBlank { "图片" }}（无法显示：${src.take(120)}）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clickable {
                    clipboard.setText(AnnotatedString(src))
                },
            )
        }
    }
}

/**
 * 通用小 LRU（图片解码缓存用）：纯 JVM 逻辑，可单测。
 * accessOrder=true：命中即刷新顺序，超过容量淘汰最久未用的条目。
 */
internal class LruCache<K : Any, V : Any>(private val maxEntries: Int = 8) {
    init {
        require(maxEntries > 0) { "maxEntries must be > 0" }
    }

    private val map = object : LinkedHashMap<K, V>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
    }

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        map[key] = value
    }

    @Synchronized
    fun clear() = map.clear()

    @Synchronized
    fun size(): Int = map.size
}

/** 全局图片位图缓存（8 张）：Markdown 内联图与证据图缩略图共用，避免滚动来回重复 IO 解码。 */
internal val ImageBitmapCache = LruCache<String, ImageBitmap>(8)

/** 按路径解码图片并走 LRU 缓存（key = 路径 + mtime，文件被覆盖后自动失效）；data: URI 走内存解码。 */
internal fun decodeImagePathCached(rawPath: String): ImageBitmap? {
    if (rawPath.startsWith("data:image")) return decodeDataUriImage(rawPath)
    val path = rawPath.removePrefix("file://")
    val stamp = runCatching { File(path).lastModified() }.getOrDefault(0L)
    val key = "$path@$stamp"
    ImageBitmapCache.get(key)?.let { return it }
    return decodeImageFile(path)?.also { ImageBitmapCache.put(key, it) }
}

/**
 * 两段式解码本地图片（不把整文件读进内存）：先 inJustDecodeBounds 读尺寸，
 * 再按 2 的幂 inSampleSize 解码。旧实现 `File.readBytes()` 会把几十 MB 的图片整个读进堆（审计 P1-4）。
 */
internal fun decodeImageFile(rawPath: String, maxSide: Int = 1280): ImageBitmap? = runCatching {
    val path = rawPath.removePrefix("file://")
    val file = File(path)
    if (!file.isFile) return@runCatching null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    while (longest / (sample * 2) >= maxSide) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeFile(path, options)?.asImageBitmap()
}.getOrNull()

/** 解码 `data:image/...;base64,...` 形式的内联图（内存数据，无文件路径）。 */
internal fun decodeDataUriImage(src: String): ImageBitmap? = runCatching {
    val idx = src.indexOf(',')
    if (idx <= 0) return@runCatching null
    val bytes = Base64.decode(src.substring(idx + 1), Base64.DEFAULT)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
}.getOrNull()

/**
 * 行内纯解析（与 Compose 无关，可单测）：返回文本片段 + 样式 + 链接。
 * 规则：反复找位置最靠前的标记，命中后把前缀作为普通片段，递归解析标记内部（支持嵌套）；
 * 找不到任何标记就原样返回；深度保护 6 层。任何分支都推进，不会死循环。
 */
internal fun parseInlineSpans(text: String): List<InlineSpan> {
    val out = ArrayList<InlineSpan>()
    collectInline(text, InlineStyle(), link = null, depth = 0, out = out)
    return out
}

private fun collectInline(
    text: String,
    base: InlineStyle,
    link: String?,
    depth: Int,
    out: MutableList<InlineSpan>,
) {
    if (text.isEmpty()) return
    if (depth > 6) {
        out.add(InlineSpan(text, base, link))
        return
    }
    var rest = text
    while (rest.isNotEmpty()) {
        val match = nextInlineMatch(rest, allowLink = link == null) ?: run {
            out.add(InlineSpan(rest, base, link))
            return
        }
        if (match.start > 0) out.add(InlineSpan(rest.substring(0, match.start), base, link))
        rest = rest.substring(match.start + match.length)
        val inner = when (match.kind) {
            InlineKind.LINK -> match.label
            else -> stripDelimiters(match.value, match.delimiter)
        }
        when (match.kind) {
            InlineKind.LINK -> collectInline(inner, base, match.url, depth + 1, out)
            InlineKind.BOLD -> collectInline(inner, base.copy(bold = true), link, depth + 1, out)
            InlineKind.STRIKE -> collectInline(inner, base.copy(strike = true), link, depth + 1, out)
            InlineKind.ITALIC -> collectInline(inner, base.copy(italic = true), link, depth + 1, out)
            // 行内代码内部不再解析（保持字面量）
            InlineKind.CODE -> out.add(InlineSpan(inner, base.copy(code = true), link))
        }
    }
}

private enum class InlineKind { BOLD, STRIKE, ITALIC, CODE, LINK }

private class InlineMatch(
    val start: Int,
    val length: Int,
    val delimiter: Int,
    val kind: InlineKind,
    val value: String,
    val label: String = "",
    val url: String? = null,
)

private fun nextInlineMatch(text: String, allowLink: Boolean): InlineMatch? {
    var best: InlineMatch? = null
    fun consider(found: MatchResult?, kind: InlineKind, delimiter: Int, url: String? = null) {
        if (found == null) return
        val current = best
        if (current == null || found.range.first < current.start) {
            best = InlineMatch(
                start = found.range.first,
                length = found.value.length,
                delimiter = delimiter,
                kind = kind,
                value = found.value,
                label = if (kind == InlineKind.LINK) found.groupValues[1] else "",
                url = url,
            )
        }
    }
    if (allowLink) {
        val link = LINK.find(text)
        if (link != null) consider(link, InlineKind.LINK, 0, url = link.groupValues[2])
    }
    consider(BOLD.find(text), InlineKind.BOLD, 2)
    consider(STRIKE.find(text), InlineKind.STRIKE, 2)
    consider(ITALIC_STAR.find(text), InlineKind.ITALIC, 1)
    consider(ITALIC_UNDER.find(text), InlineKind.ITALIC, 1)
    consider(CODE_SPAN.find(text), InlineKind.CODE, 1)
    return best
}

/** 去掉首尾定界符，得到标记内部的内容。 */
private fun stripDelimiters(full: String, delimiter: Int): String {
    if (delimiter <= 0) return full
    return if (full.length >= delimiter * 2) {
        full.substring(delimiter, full.length - delimiter)
    } else {
        full
    }
}

/** 把一行 Markdown 行内文本编译成 AnnotatedString（样式 + 可点链接）。 */
internal fun buildMarkdownText(
    text: String,
    inlineCodeBackground: Color,
    linkColor: Color,
    onOpenLink: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    parseInlineSpans(text).forEach { span ->
        val spanStyle = SpanStyle(
            fontWeight = if (span.style.bold) FontWeight.Bold else null,
            fontStyle = if (span.style.italic) FontStyle.Italic else null,
            textDecoration = when {
                span.style.strike -> TextDecoration.LineThrough
                span.link != null -> TextDecoration.Underline
                else -> null
            },
            fontFamily = if (span.style.code) FontFamily.Monospace else null,
            background = if (span.style.code) inlineCodeBackground else Color.Unspecified,
            color = if (span.link != null) linkColor else Color.Unspecified,
        )
        val url = span.link
        if (url != null) {
            withLink(
                LinkAnnotation.Clickable(
                    tag = url,
                    styles = TextLinkStyles(style = spanStyle),
                    linkInteractionListener = { onOpenLink(url) },
                ),
            ) {
                append(span.text)
            }
        } else {
            withStyle(spanStyle) { append(span.text) }
        }
    }
}

/** 围栏代码块：圆角 Surface + 等宽字体 + 横向滚动 + 一键复制（长命令不用整段消息复制）。 */
@Composable
private fun CodeBlockView(language: String?, code: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(code) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200)
            copied = false
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!language.isNullOrBlank()) {
                    Text(
                        text = language,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                IconButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(code))
                        copied = true
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = if (copied) "已复制代码" else "复制代码",
                        modifier = Modifier.size(16.dp),
                        tint = if (copied) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            SelectionContainer {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = code,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 块级解析：逐行扫描，代码块优先；其余行依次尝试标题/表格/图片/引用/水平线/列表，
// 都不匹配就归入段落，连续多行合并为一个段落。任何分支都会推进 i，不会死循环。
// ---------------------------------------------------------------------------

internal fun parseMarkdown(text: String): List<MdBlock> {
    if (text.isBlank()) return emptyList()
    val lines = text.replace("\r\n", "\n").split('\n')
    val blocks = mutableListOf<MdBlock>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i].trim()

        // 1) 围栏代码块：``` 或 ```lang 开头，到下一个 ``` 或文本结尾
        if (line.startsWith(FENCE)) {
            val language = line.removePrefix(FENCE).trim().ifBlank { null }
            val code = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trim().startsWith(FENCE)) {
                code.add(lines[i])
                i++
            }
            if (i < lines.size) i++ // 消费闭合围栏；未闭合则已到文本结尾
            while (code.isNotEmpty() && code.first().isBlank()) code.removeAt(0)
            while (code.isNotEmpty() && code.last().isBlank()) code.removeAt(code.size - 1)
            blocks.add(MdBlock.CodeBlock(language, code.joinToString("\n")))
            continue
        }

        // 2) 空行只做块分隔
        if (line.isEmpty()) {
            i++
            continue
        }

        // 3) GFM 表格：| a | b | 后跟 |---| 分隔行
        if (line.startsWith("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1])) {
            val header = splitTableRow(line)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size && lines[i].trim().startsWith("|")) {
                rows.add(splitTableRow(lines[i]))
                i++
            }
            blocks.add(MdBlock.Table(header, rows))
            continue
        }

        // 4) 独占一行的图片
        val image = IMAGE_BLOCK.matchEntire(line)
        if (image != null) {
            blocks.add(MdBlock.Image(image.groupValues[1], image.groupValues[2]))
            i++
            continue
        }

        // 5) 引用：连续 > 行合并为一段
        if (line.startsWith(">")) {
            val quote = mutableListOf<String>()
            while (i < lines.size && lines[i].trim().startsWith(">")) {
                quote.add(lines[i].trim().removePrefix(">").trimStart())
                i++
            }
            blocks.add(MdBlock.Quote(quote.joinToString("\n")))
            continue
        }

        // 6) 水平线：--- 或 ***
        if (isHorizontalRule(line)) {
            blocks.add(MdBlock.Divider)
            i++
            continue
        }

        // 7) 无序列表
        if (line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ")) {
            blocks.add(MdBlock.BulletItem(line.substring(2).trim()))
            i++
            continue
        }

        // 8) 有序列表：保留原编号
        val ordered = ORDERED_ITEM.find(line)
        if (ordered != null) {
            blocks.add(MdBlock.OrderedItem(ordered.groupValues[1] + ".", ordered.groupValues[2].trim()))
            i++
            continue
        }

        // 9) 标题：# / ## / ###（也容忍 "#标题" 写法）
        val headingLevel = headingLevel(line)
        if (headingLevel != null) {
            blocks.add(MdBlock.Heading(headingLevel, line.substring(headingLevel).trimStart()))
            i++
            continue
        }

        // 10) 普通段落：吃到下一个块级起始（含空行）为止，至少消费本行
        val paragraph = mutableListOf<String>()
        do {
            paragraph.add(lines[i].trim())
            i++
        } while (i < lines.size && !isBlockStart(lines[i]))
        while (paragraph.size > 1 && paragraph.last().isEmpty()) paragraph.removeAt(paragraph.size - 1)
        val joined = paragraph.joinToString("\n").trim()
        if (joined.isNotEmpty()) blocks.add(MdBlock.Paragraph(joined))
    }
    return blocks
}

/** 这一行是否会开启一个新的块（用于段落收集时判断是否停下）。 */
private fun isBlockStart(rawLine: String): Boolean {
    val line = rawLine.trim()
    return line.isEmpty() ||
        line.startsWith(FENCE) ||
        line.startsWith(">") ||
        isHorizontalRule(line) ||
        line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ") ||
        ORDERED_ITEM.containsMatchIn(line) ||
        headingLevel(line) != null ||
        IMAGE_BLOCK.matches(line) ||
        line.startsWith("|")
}

/** 表格分隔行：只由 | - : 空格组成，且至少有一个 - */
private fun isTableSeparator(rawLine: String): Boolean {
    val line = rawLine.trim()
    if (!line.contains('|') || !line.contains('-')) return false
    return line.all { it == '|' || it == '-' || it == ':' || it.isWhitespace() }
}

/** 把 `| a | b |` 拆成单元格（去掉首尾竖线、逐格 trim）。 */
internal fun splitTableRow(rawLine: String): List<String> =
    rawLine.trim().trim('|').split('|').map { it.trim() }

private fun headingLevel(line: String): Int? {
    if (!line.startsWith("#")) return null
    var level = 0
    while (level < line.length && line[level] == '#') level++
    return if (level in 1..3) level else null
}

/** 水平线：去掉首尾空白后整行只有 --- 或 ***（至少 3 个字符）。 */
private fun isHorizontalRule(line: String): Boolean {
    if (line.length < 3) return false
    return line.all { it == '-' } || line.all { it == '*' }
}
