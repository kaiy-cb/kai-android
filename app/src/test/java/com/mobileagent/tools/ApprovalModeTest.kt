package com.mobileagent.tools

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 审批档位的默认值约定（用户要求默认「自动审核」）。
 *
 * 安全边界单测在 CommandRiskTest（AUTO 下命令不能证明安全仍会问、deny 最高优先），
 * 这里只钉"缺省/坏数据回落到哪个档位"。
 */
class ApprovalModeTest {

    @Test
    fun missingOrUnknownId_defaultsToAuto() {
        assertEquals(ApprovalMode.AUTO, ApprovalMode.fromId(null))
        assertEquals(ApprovalMode.AUTO, ApprovalMode.fromId(""))
        assertEquals(ApprovalMode.AUTO, ApprovalMode.fromId("not-a-mode"))
    }

    @Test
    fun explicitIds_arePreserved() {
        assertEquals(ApprovalMode.ASK, ApprovalMode.fromId("ASK"))
        assertEquals(ApprovalMode.AUTO, ApprovalMode.fromId("auto"))
        assertEquals(ApprovalMode.YOLO, ApprovalMode.fromId("yolo"))
    }
}
