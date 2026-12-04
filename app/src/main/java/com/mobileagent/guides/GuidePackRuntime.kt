package com.mobileagent.guides

/**
 * 进程内的 Guide Pack 只读视图（`@Volatile` 单点持有）。
 *
 * 为什么需要它：`DomainRouter` / `CaseFormat` 这类**纯逻辑 object**（无 Hilt 注入、在热路径上）
 * 需要同步读文案；由 [GuidePackRepository] 在缓存加载/网络刷新成功后 [install] 进来。
 * 未加载时所有访问返回中性兜底（空/null + 极简模板），**绝不阻塞**调用方。
 */
object GuidePackRuntime {

    @Volatile
    private var pack: GuidePackPayload? = null

    @Volatile
    private var version: Int = 0

    /** 是否已加载到云端文案包（false = 只能用中性兜底）。 */
    fun isLoaded(): Boolean = pack != null

    /** 当前文案包版本（未加载 = 0，供界面/日志展示）。 */
    fun loadedVersion(): Int = version

    /** 由 Repository 调用：安装/清空（null = 清除）。 */
    fun install(payload: GuidePackPayload?, packVersion: Int = 0) {
        pack = payload
        version = if (payload == null) 0 else packVersion
    }

    /** 全部 playbook（未加载 = 空列表 → 调用方给中性提示）。 */
    fun playbooks(): List<Playbook> = pack?.playbooks.orEmpty()

    fun playbookById(id: String): Playbook? = pack?.playbookById(id)

    /** 领域提示文本：按 label 查；未加载/无该领域 = null（调用方不注入）。 */
    fun domainHint(label: String): String? = pack?.domainHint(label)

    /** 案件报告模板：未加载时返回极简中性模板。 */
    fun caseTemplate(): CaseTemplate = pack?.caseTemplate?.resolved() ?: CaseTemplate.FALLBACK

    /** 工具步骤文案：`group/key`；未加载/无该键 = null（调用方给中性短提示）。 */
    fun toolHint(group: String, key: String): String? = pack?.toolHint(group, key)

    /** 某个工具的全部文案键（渲染模板等）：未加载 = 空 map。 */
    fun toolHints(group: String): Map<String, String> = pack?.toolHints?.get(group).orEmpty()

    /** 仅供测试：直接读取当前原始 payload。 */
    internal fun currentForTest(): GuidePackPayload? = pack
}
