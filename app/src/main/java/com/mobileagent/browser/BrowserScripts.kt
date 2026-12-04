package com.mobileagent.browser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 页面上的一个可操作元素（ref 是本次快照内有效的编号，不跨页面保存）。 */
data class BrowserElement(
    val ref: Int,
    val tag: String,
    val text: String,
    val type: String = "",
    val value: String = "",
    val href: String = "",
)

/** 一次页面快照：标题/地址/正文摘要/可操作元素。 */
data class PageSnapshot(
    val title: String,
    val url: String,
    val text: String,
    val elements: List<BrowserElement>,
)

/**
 * 内置浏览器的 JS 脚本构造与结果解析（纯逻辑，可单测）。
 *
 * 安全约束（重要）：
 * - 模型**不能**提供任意 JS：这里只接受 ref（整数）、text（字符串）、direction（枚举），
 *   由客户端拼成固定模板；字符串一律 JSON 转义后嵌入，杜绝脚本注入；
 * - 读取/点击的 DOM 选择器只用 `data-kai-ref`，不改页面业务逻辑。
 */
object BrowserScripts {

    /** 页面里最多收集多少个可操作元素（太多会撑爆上下文）。 */
    const val MAX_ELEMENTS = 120

    /** 正文摘要上限（字符）。 */
    const val MAX_TEXT = 4000

    private val json = Json { ignoreUnknownKeys = true }

    /** 快照脚本：返回 JSON 字符串。 */
    fun snapshotScript(): String = """
        (() => {
          const clean = (s) => (s || '').replace(/\s+/g, ' ').trim();
          const visible = (el) => {
            try {
              const r = el.getBoundingClientRect();
              const st = window.getComputedStyle(el);
              return r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none';
            } catch (e) { return false; }
          };
          const sel = 'a,button,input,textarea,select,[role=button],[role=link],[role=tab],[onclick]';
          const nodes = Array.from(document.querySelectorAll(sel)).filter(visible).slice(0, $MAX_ELEMENTS);
          const elements = [];
          nodes.forEach((el, i) => {
            const ref = i + 1;
            el.setAttribute('data-kai-ref', String(ref));
            elements.push({
              ref: ref,
              tag: (el.tagName || '').toLowerCase(),
              text: clean(el.innerText || el.value || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || el.getAttribute('name') || '').slice(0, 120),
              type: (el.getAttribute('type') || ''),
              value: clean(el.value || '').slice(0, 120),
              href: clean(el.getAttribute('href') || '').slice(0, 200)
            });
          });
          const bodyText = ((document.body && document.body.innerText) || '').replace(/\n{3,}/g, '\n\n').slice(0, $MAX_TEXT);
          return JSON.stringify({
            title: clean(document.title || ''),
            url: String(location.href || ''),
            text: bodyText,
            elements: elements
          });
        })()
    """.trimIndent()

    fun clickScript(ref: Int): String {
        require(ref > 0) { "ref must be positive" }
        return """
            (() => {
              const el = document.querySelector('[data-kai-ref="$ref"]');
              if (!el) return 'NOT_FOUND';
              el.scrollIntoView({block: 'center'});
              el.click();
              return 'OK';
            })()
        """.trimIndent()
    }

    /** 输入文本 + 触发 input/change；submit=true 时拼一次回车事件。 */
    fun inputScript(ref: Int, text: String, submit: Boolean): String {
        require(ref > 0) { "ref must be positive" }
        val literal = JsonPrimitive(text).toString()
        return """
            (() => {
              const el = document.querySelector('[data-kai-ref="$ref"]');
              if (!el) return 'NOT_FOUND';
              el.focus();
              const isArea = el.tagName && el.tagName.toLowerCase() === 'textarea';
              const proto = isArea ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
              const desc = Object.getOwnPropertyDescriptor(proto, 'value');
              if (desc && desc.set) desc.set.call(el, $literal); else el.value = $literal;
              el.dispatchEvent(new Event('input', {bubbles: true}));
              el.dispatchEvent(new Event('change', {bubbles: true}));
              ${if (submit) "el.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true}));" else ""}
              return 'OK';
            })()
        """.trimIndent()
    }

    fun scrollScript(direction: String, amount: Double = 0.75): String {
        require(direction in setOf("up", "down")) { "direction must be up/down" }
        val sign = if (direction == "down") 1 else -1
        val px = "Math.round(window.innerHeight * $amount)"
        return "(() => { window.scrollBy(0, $sign * $px); return 'OK'; })()"
    }

    /**
     * 页面结构探针：一次采集**确定性指标**（尺寸/溢出/坏图/可点元素），返回 JSON。
     *
     * 为什么不用截图：这些问题是"可判定"的（宽度比较、naturalWidth 是否为 0），
     * 用 DOM 判定既准又免费；截图只留给"好不好看"这类人眼判断。
     */
    fun probeScript(): String = """
        (() => {
          const clean = (s) => (s || '').replace(/\s+/g, ' ').trim();
          const vis = (el) => {
            try {
              const r = el.getBoundingClientRect();
              const st = window.getComputedStyle(el);
              return r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none';
            } catch (e) { return false; }
          };
          const de = document.documentElement;
          const broken = [];
          const imgs = Array.from(document.images || []);
          imgs.forEach((im) => {
            const src = String(im.currentSrc || im.src || '');
            if (im.complete && im.naturalWidth === 0 && src) broken.push(src.slice(0, 200));
          });
          // 内容撑破容器：自身可滚动宽度明显大于可视宽度（横向溢出根因）
          const overflowing = [];
          const all = Array.from(document.querySelectorAll('body *'));
          for (let i = 0; i < all.length && overflowing.length < 8; i++) {
            const el = all[i];
            try {
              if (!vis(el)) continue;
              if (el.scrollWidth > el.clientWidth + 4 && el.clientWidth > 0) {
                const id = el.id ? ('#' + el.id) : '';
                const cls = (el.className && typeof el.className === 'string')
                  ? ('.' + el.className.split(/\s+/).filter(Boolean).slice(0, 2).join('.')) : '';
                overflowing.push((el.tagName || '').toLowerCase() + id + cls);
              }
            } catch (e) {}
          }
          const taps = Array.from(document.querySelectorAll('a,button,[role=button],input[type=submit]')).filter(vis);
          const smallTaps = taps.filter((el) => {
            try { const r = el.getBoundingClientRect(); return r.width < 44 || r.height < 44; } catch (e) { return false; }
          }).length;
          const text = ((document.body && document.body.innerText) || '');
          // 2026-10-29 真机内测补充：WebView 在没有 viewport meta 的页面上会把宽内容
          // "缩到能显示"（shrink-to-fit），此时文档不横向溢出，但整页被缩小 → 手机上字小、
          // 难点、像"布局对了其实不能看"。这两个指标专门抓这种情况。
          const vpMeta = !!document.querySelector('meta[name="viewport"]');
          const vvScale = (window.visualViewport && window.visualViewport.scale)
            ? Number(window.visualViewport.scale) : 1;
          const dpr = window.devicePixelRatio || 1;
          return JSON.stringify({
            title: clean(document.title || ''),
            url: String(location.href || ''),
            vw: window.innerWidth || 0,
            vh: window.innerHeight || 0,
            dw: de ? de.scrollWidth : 0,
            dh: de ? de.scrollHeight : 0,
            nodes: all.length,
            clickables: taps.length,
            imgs: imgs.length,
            brokenImgs: broken,
            overflowing: overflowing,
            smallTaps: smallTaps,
            textLen: text.length,
            hasViewportMeta: vpMeta,
            scale: Math.round(vvScale * 1000) / 1000,
            dpr: Math.round(dpr * 100) / 100
          });
        })()
    """.trimIndent()

    /**
     * 声明式断言脚本：checks 是**白名单类型的数据**（不是任意 JS），拼进固定模板。
     *
     * 安全：checks 来自模型，但只会被当成数据（type/selector/text/min/max 白名单字段），
     * 且整段 JSON 用 [JsonPrimitive] 序列化后嵌入 —— 无法跳出字符串注入脚本。
     */
    fun assertScript(checksJson: String): String = """
        (() => {
          const checks = $checksJson;
          const vis = (el) => {
            try {
              const r = el.getBoundingClientRect();
              const st = window.getComputedStyle(el);
              return r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none';
            } catch (e) { return false; }
          };
          const textOf = (el) => ((el && (el.innerText || el.textContent)) || '');
          const out = [];
          for (let i = 0; i < checks.length; i++) {
            const c = checks[i] || {};
            let pass = false;
            let detail = '';
            try {
              if (c.type === 'selector_exists') {
                const el = document.querySelector(c.selector || '');
                pass = !!el; detail = pass ? '找到元素' : '未找到 ' + (c.selector || '(空选择器)');
              } else if (c.type === 'selector_visible') {
                const el = document.querySelector(c.selector || '');
                pass = !!el && vis(el); detail = !el ? '未找到元素' : (pass ? '可见' : '存在但不可见（display/visibility/尺寸为 0）');
              } else if (c.type === 'text_contains') {
                const el = c.selector ? document.querySelector(c.selector) : document.body;
                const t = textOf(el);
                pass = !!el && t.indexOf(c.text || '') >= 0;
                detail = !el ? '未找到元素' : (pass ? '包含目标文字' : '文字未出现（当前长度 ' + t.length + '）');
              } else if (c.type === 'element_count') {
                const n = document.querySelectorAll(c.selector || '').length;
                const lo = (c.min === null || c.min === undefined) ? 0 : c.min;
                const hi = (c.max === null || c.max === undefined) ? Number.MAX_SAFE_INTEGER : c.max;
                pass = n >= lo && n <= hi; detail = '实际 ' + n + ' 个（要求 ' + lo + '~' + (hi === Number.MAX_SAFE_INTEGER ? '∞' : hi) + '）';
              } else if (c.type === 'no_horizontal_overflow') {
                const de = document.documentElement;
                const dw = de ? de.scrollWidth : 0;
                pass = dw <= (window.innerWidth || 0) + 2;
                detail = '文档宽 ' + dw + ' / 视口宽 ' + (window.innerWidth || 0);
              } else if (c.type === 'images_loaded') {
                const bad = Array.from(document.images || []).filter((im) => im.complete && im.naturalWidth === 0 && (im.currentSrc || im.src));
                pass = bad.length === 0; detail = bad.length === 0 ? '全部加载成功' : (bad.length + ' 张加载失败');
              } else if (c.type === 'tap_target_min') {
                const min = (c.min === null || c.min === undefined) ? 44 : c.min;
                const taps = Array.from(document.querySelectorAll('a,button,[role=button],input[type=submit]')).filter(vis);
                const small = taps.filter((el) => {
                  try { const r = el.getBoundingClientRect(); return r.width < min || r.height < min; } catch (e) { return false; }
                });
                pass = small.length === 0; detail = small.length + ' 个可点元素小于 ' + min + 'px';
              } else {
                detail = '该断言由客户端判定：' + c.type;
              }
            } catch (e) {
              pass = false; detail = '断言执行异常：' + e;
            }
            out.push({ index: i, pass: pass, detail: detail });
          }
          return JSON.stringify(out);
        })()
    """.trimIndent()

    /** 把断言项序列化成 JS 里能直接用的 JSON 数组字面量（防注入）。 */
    fun assertChecksLiteral(specs: List<com.mobileagent.browser.AssertSpec>): String = buildString {
        append('[')
        specs.forEachIndexed { i, s ->
            if (i > 0) append(',')
            append('{')
            append("\"type\":").append(JsonPrimitive(s.type))
            if (s.selector.isNotEmpty()) append(",\"selector\":").append(JsonPrimitive(s.selector))
            if (s.text.isNotEmpty()) append(",\"text\":").append(JsonPrimitive(s.text))
            s.min?.let { append(",\"min\":").append(it) }
            s.max?.let { append(",\"max\":").append(it) }
            append('}')
        }
        append(']')
    }


    /** 解析快照脚本返回的 JSON；解析失败返回 null（页面可能加载中/被拦截）。 */
    fun parseSnapshot(raw: String?): PageSnapshot? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "null") return null
        return runCatching {
            val root = json.parseToJsonElement(text) as? JsonObject ?: return null
            val title = root["title"]?.jsonPrimitive?.content.orEmpty()
            val url = root["url"]?.jsonPrimitive?.content.orEmpty()
            val body = root["text"]?.jsonPrimitive?.content.orEmpty()
            val elements = (root["elements"] as? JsonArray).orEmpty().mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val ref = obj["ref"]?.jsonPrimitive?.content?.toIntOrNull() ?: return@mapNotNull null
                BrowserElement(
                    ref = ref,
                    tag = obj["tag"]?.jsonPrimitive?.content.orEmpty(),
                    text = obj["text"]?.jsonPrimitive?.content.orEmpty(),
                    type = obj["type"]?.jsonPrimitive?.content.orEmpty(),
                    value = obj["value"]?.jsonPrimitive?.content.orEmpty(),
                    href = obj["href"]?.jsonPrimitive?.content.orEmpty(),
                )
            }
            PageSnapshot(title = title, url = url, text = body, elements = elements)
        }.getOrNull()
    }

    /** 给模型的紧凑文本（控制 token）。 */
    fun renderSnapshot(snapshot: PageSnapshot): String = buildString {
        appendLine("页面：${snapshot.title.ifBlank { "(无标题)" }}")
        appendLine("地址：${snapshot.url}")
        if (snapshot.text.isNotBlank()) {
            appendLine("正文摘要：")
            appendLine(snapshot.text.take(2_500))
        }
        if (snapshot.elements.isNotEmpty()) {
            appendLine()
            appendLine("可操作元素（用 browser_click/browser_input 时传 ref）：")
            snapshot.elements.take(60).forEach { e ->
                val label = e.text.ifBlank { e.value }.ifBlank { e.href }.take(80)
                val extra = buildString {
                    if (e.type.isNotBlank()) append(" type=").append(e.type)
                    if (e.value.isNotBlank()) append(" value=").append(e.value.take(40))
                }
                appendLine("[${e.ref}] <${e.tag}> \"$label\"$extra")
            }
        } else {
            appendLine()
            appendLine("（本页没有识别到可点击/可输入元素；可用 browser_scroll 或直接读正文）")
        }
    }.trimEnd()

    /** 元素列表为空时也返回 false，便于工具层给"页面可能还在加载"的提示。 */
    fun looksReady(snapshot: PageSnapshot?): Boolean = snapshot != null && (snapshot.text.isNotBlank() || snapshot.elements.isNotEmpty())
}
