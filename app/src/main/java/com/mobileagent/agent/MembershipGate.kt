package com.mobileagent.agent

/**
 * 订阅/付费文案的唯一来源（**2026-11-07 用户拍板后只剩云同步收费**）。
 *
 * 历史：这里曾经承载"档位会员锁 / 降级提示 / 子代理会员文案"。四档重设计 + 全免费后，
 * 档位/子代理/团队/定时任务都免费，这些文案与函数全部删除；本文件只保留：
 * - [SUBSCRIPTION_REQUIRED_MESSAGE]：订阅（云同步）相关提示的通用前缀；
 * - [SUBAGENT_LEGACY_MESSAGE]：旧版本可能仍引用的历史文案常量（不再用于任何门禁）。
 *
 * 云同步的付费提示正文在 `CloudSyncMembershipUi` / `CloudSync`（那是唯一收费功能的 UI）。
 */
object MembershipGate {

    /** 通用订阅提示（云同步使用；不要在工具/档位里用它挡能力）。 */
    const val SUBSCRIPTION_REQUIRED_MESSAGE = "云同步是会员功能，开通后可用（本地数据不受影响）"

    /** 历史常量（旧版本/旧测试引用；2026-11-07 后不再用于任何门禁）。 */
    const val SUBAGENT_LOCKED_MESSAGE = SUBSCRIPTION_REQUIRED_MESSAGE
}
