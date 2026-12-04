package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutEntryTest {

    @Test
    fun voiceRequestIsConsumedExactlyOnce() {
        // 清掉可能残留的状态（单例对象，测试间共享）
        ShortcutEntry.consumeVoice()
        assertFalse(ShortcutEntry.consumeVoice())

        ShortcutEntry.requestVoice()
        assertTrue(ShortcutEntry.consumeVoice())
        assertFalse(ShortcutEntry.consumeVoice())
    }
}
