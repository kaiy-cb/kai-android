package com.mobileagent.ui.chat

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 第三方文件选择 contract 的结果解析（2026-11-18：文件选择改为可跳 MT 管理器等第三方）。
 * createIntent 的 EXTRA_ALLOW_MULTIPLE / 不加 CATEGORY_OPENABLE（MT 没声明它）是行为契约，
 * 一并锁定。
 */
@RunWith(RobolectricTestRunner::class)
class ThirdPartyFilePickContractTest {

    private val contract = ThirdPartyFilePickContract()

    @Test
    fun createIntentWrapsChooserWithGetContentTarget() {
        // Android 11+ 会把裸 GET_CONTENT 自动路由到系统 DocumentsUI——必须包 createChooser
        // 才会弹「用哪个应用选文件」列表（MT 管理器等第三方才有机会出现）。
        val intent = contract.createIntent(
            org.robolectric.RuntimeEnvironment.getApplication(), "*/*",
        )
        assertEquals(Intent.ACTION_CHOOSER, intent.action)
        val target = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertEquals(Intent.ACTION_GET_CONTENT, target?.action)
        assertEquals("*/*", target?.type)
        // CATEGORY_OPENABLE 会让 MT 管理器等第三方在列表里消失——绝不能加
        assertEquals(false, target?.categories?.contains(Intent.CATEGORY_OPENABLE) ?: false)
        assertEquals(true, target?.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) ?: false)
    }

    @Test
    fun parseSingleDataUri() {
        val intent = Intent().setData(Uri.parse("file:///sdcard/a.zip"))
        val out = contract.parseResult(-1, intent)
        assertEquals(listOf(Uri.parse("file:///sdcard/a.zip")), out)
    }

    @Test
    fun parseClipDataMultipleSelection() {
        val u1 = Uri.parse("file:///sdcard/a.zip")
        val u2 = Uri.parse("content://mt/b.txt")
        val clip = ClipData.newRawUri("files", u1)
        clip.addItem(ClipData.Item(u2))
        val intent = Intent().apply { setClipData(clip) }
        val out = contract.parseResult(-1, intent)
        assertEquals(2, out.size)
        assertEquals(u1, out[0])
        assertEquals(u2, out[1])
    }

    @Test
    fun parseNullIntentGivesEmpty() {
        assertEquals(emptyList<Uri>(), contract.parseResult(0, null))
    }
}
