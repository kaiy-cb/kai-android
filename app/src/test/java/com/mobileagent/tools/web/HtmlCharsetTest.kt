package com.mobileagent.tools.web

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网页字符集识别。
 *
 * 真 bug：原来固定按 UTF-8 解码，GBK/GB2312 的中文站点整页乱码（抓到一坨问号）。
 */
class HtmlCharsetTest {

    private fun gbk(text: String): ByteArray = text.toByteArray(Charset.forName("gb18030"))

    // ---------- 第一层：HTTP 头 ----------

    @Test
    fun readsCharsetFromContentTypeHeader() {
        assertEquals(Charset.forName("gb18030"), HtmlCharset.fromContentType("text/html; charset=gbk"))
        assertEquals(StandardCharsets.UTF_8, HtmlCharset.fromContentType("text/html; charset=UTF-8"))
        assertEquals(StandardCharsets.UTF_8, HtmlCharset.fromContentType("application/json;charset=utf-8"))
        assertNull(HtmlCharset.fromContentType("text/html"))
        assertNull(HtmlCharset.fromContentType(null))
    }

    @Test
    fun headerWinsOverEverything() {
        // 头声明 gbk，内容也确实是 gbk —— 必须按 gbk 解出正确中文
        val html = "<html><body>中文测试</body></html>"
        val decoded = HtmlCharset.decode(gbk(html), "text/html; charset=gbk")
        assertTrue("头声明的编码要生效：$decoded", decoded.contains("中文测试"))
    }

    // ---------- 第二层：HTML meta ----------

    @Test
    fun readsCharsetFromMetaTag() {
        val a = "<html><head><meta charset=\"gbk\"></head></html>".toByteArray(StandardCharsets.ISO_8859_1)
        assertEquals(Charset.forName("gb18030"), HtmlCharset.fromMeta(a))

        val b = ("<html><head><meta http-equiv=\"Content-Type\" content=\"text/html; charset=gb2312\">" +
            "</head></html>").toByteArray(StandardCharsets.ISO_8859_1)
        assertEquals(Charset.forName("gb18030"), HtmlCharset.fromMeta(b))
    }

    @Test
    fun metaRescuesPagesWithoutCharsetHeader() {
        // 真机常见：Content-Type 里没有 charset，只有 meta 声明
        val html = "<html><head><meta charset=\"gbk\"></head><body>中文测试</body></html>"
        val decoded = HtmlCharset.decode(gbk(html), "text/html")
        assertTrue("meta 声明的编码要生效：$decoded", decoded.contains("中文测试"))
    }

    // ---------- 第三层：字节合法性回退 ----------

    @Test
    fun validUtf8IsDetected() {
        assertTrue(HtmlCharset.isValidUtf8("中文 UTF-8 测试".toByteArray(StandardCharsets.UTF_8)))
        assertTrue(HtmlCharset.isValidUtf8("plain ascii".toByteArray(StandardCharsets.UTF_8)))
        assertTrue(HtmlCharset.isValidUtf8(ByteArray(0)))
    }

    @Test
    fun gbkBytesAreNotValidUtf8() {
        assertFalse("GBK 的中文不该被当成合法 UTF-8", HtmlCharset.isValidUtf8(gbk("中文测试内容")))
    }

    @Test
    fun fallsBackToGb18030WhenNothingIsDeclared() {
        // 既没有头声明、也没有 meta，内容还是 GBK —— 以前必然乱码，现在要能读对
        val bytes = gbk("<html><body>这是一段中文，没有任何编码声明</body></html>")
        val decoded = HtmlCharset.decode(bytes, null)
        assertTrue("没有声明时也要认出中文：$decoded", decoded.contains("这是一段中文"))
    }

    @Test
    fun plainUtf8WithoutDeclarationStillWorks() {
        val bytes = "<html><body>没有声明但是 UTF-8 的中文</body></html>".toByteArray(StandardCharsets.UTF_8)
        val decoded = HtmlCharset.decode(bytes, "text/html")
        assertTrue(decoded.contains("没有声明但是 UTF-8 的中文"))
    }

    // ---------- 边界 ----------

    @Test
    fun unknownCharsetNameFallsThroughInsteadOfCrashing() {
        // 站点瞎写编码名时不能崩，也不能返回 null 让上层炸
        assertNull(HtmlCharset.of("不存在的编码"))
        val html = "<html><body>中文</body></html>"
        val decoded = HtmlCharset.decode(html.toByteArray(StandardCharsets.UTF_8), "text/html; charset=乱写的")
        assertTrue(decoded.contains("中文"))
    }

    @Test
    fun handlesEmptyInput() {
        assertEquals("", HtmlCharset.decode(ByteArray(0), "text/html; charset=utf-8"))
        assertEquals("", HtmlCharset.decode(ByteArray(0), null))
    }

    @Test
    fun normalizesCommonAliasesToGb18030() {
        // GB18030 是 GBK/GB2312 的超集，统一用它更安全（生僻字也能解）
        assertEquals(Charset.forName("gb18030"), HtmlCharset.of("gb2312"))
        assertEquals(Charset.forName("gb18030"), HtmlCharset.of("GBK"))
        assertEquals(StandardCharsets.UTF_8, HtmlCharset.of("utf8"))
    }
}
