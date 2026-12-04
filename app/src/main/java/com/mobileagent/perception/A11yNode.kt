package com.mobileagent.perception

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** 把 AccessibilityNodeInfo 树适配成 [DumpNode]。 */
class A11yNode(private val node: AccessibilityNodeInfo) : DumpNode {

    override val className: String get() = node.className?.toString() ?: ""
    override val text: String? get() = node.text?.toString()
    override val contentDescription: String? get() = node.contentDescription?.toString()
    override val viewId: String? get() = node.viewIdResourceName
    override val clickable: Boolean get() = node.isClickable
    override val longClickable: Boolean get() = node.isLongClickable
    override val editable: Boolean get() = node.isEditable
    override val scrollable: Boolean get() = node.isScrollable
    override val checkable: Boolean get() = node.isCheckable
    override val checked: Boolean get() = node.isChecked
    override val enabled: Boolean get() = node.isEnabled
    override val visible: Boolean get() = node.isVisibleToUser

    override val bounds: IntArray
        get() {
            val r = Rect()
            node.getBoundsInScreen(r)
            return intArrayOf(r.left, r.top, r.right, r.bottom)
        }

    override val payload: Any get() = node

    override val children: List<DumpNode>
        get() {
            val out = ArrayList<DumpNode>(node.childCount)
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                out.add(A11yNode(c))
            }
            return out
        }
}
