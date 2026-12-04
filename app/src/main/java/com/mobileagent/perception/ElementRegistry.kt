package com.mobileagent.perception

/** 保存最近一次 dump 的元素，供 tap/input 等工具按 element_id 定位节点。 */
class ElementRegistry {

    @Volatile
    private var elements: List<UiElement> = emptyList()

    fun update(list: List<UiElement>) {
        elements = list
    }

    fun get(id: Int): UiElement? = elements.firstOrNull { it.id == id }

    fun all(): List<UiElement> = elements

    fun clear() {
        elements = emptyList()
    }
}
