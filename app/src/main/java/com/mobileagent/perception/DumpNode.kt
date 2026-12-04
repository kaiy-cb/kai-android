package com.mobileagent.perception

/**
 * 对无障碍节点树的抽象。生产环境由 [A11yNode] 包装 AccessibilityNodeInfo，
 * 单元测试直接用假实现，从而让裁剪/格式化逻辑可以脱离 Android 框架测试。
 */
interface DumpNode {
    val className: String
    val text: String?
    val contentDescription: String?
    val viewId: String?
    val clickable: Boolean
    val longClickable: Boolean
    val editable: Boolean
    val scrollable: Boolean
    val checkable: Boolean
    val checked: Boolean
    val enabled: Boolean
    val visible: Boolean

    /** [left, top, right, bottom] 屏幕坐标 */
    val bounds: IntArray

    /** 生产环境为 AccessibilityNodeInfo，测试为 null */
    val payload: Any?

    val children: List<DumpNode>
}
