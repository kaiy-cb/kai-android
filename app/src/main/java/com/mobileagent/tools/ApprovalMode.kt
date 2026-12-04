package com.mobileagent.tools

/** 工具执行的权限模式（对齐 Codex 的审批档位）。 */
enum class ApprovalMode(val label: String, val description: String) {
    /** 逐次询问：任何有风险的操作都需要确认 */
    ASK("逐次询问", "所有有风险的操作都需要你确认（界面点击、下载、写文件也会问）"),
    /**
     * 自动审核（2026-11-18 智能化，用户拍板"聪明一点，该拦才拦"）：
     * 常规开发操作直接做——界面操作、下载、写文件、在自己文件夹里跑脚本/建目录/
     * 复制/清理临时文件都不问；命令涉及系统区域、删一大片、装/卸/停应用、
     * 跑来路不明的脚本才会先问（判定=作用范围+可恢复性，见 CommandRisk.autoTierSmartApprove）。
     *
     * 说明文案必须与真实行为一致（CommandRisk.needsApproval + autoTierSkip）。
     */
    AUTO(
        "自动审核",
        "界面操作、下载、写文件直接执行；命令在你自己的文件夹里（如 Download）跑脚本、" +
            "建目录、复制、清理临时文件也不问；涉及系统区域、删一大片、装/卸/停应用、" +
            "跑来路不明的脚本会先问",
    ),
    /** 完全同意：所有操作直接执行，不再询问（切换时会先弹一次风险确认） */
    YOLO("完全同意", "所有操作直接执行、不再询问；只有你在设置里标记为拦截的仍会被拦"),
    ;

    companion object {
        /**
         * 默认「自动审核」（用户明确要求）：没手动改过设置的老用户升级后也走 AUTO。
         * 安全边界不变：permissions.txt 的 deny 永远最高优先；SEVERE 级操作
         * （卸载/格式化/刷机/改系统）任何档位都会问或拦（见 CommandRisk.needsApproval）。
         */
        fun fromId(id: String?): ApprovalMode =
            entries.firstOrNull { it.name.equals(id, ignoreCase = true) } ?: AUTO
    }
}
