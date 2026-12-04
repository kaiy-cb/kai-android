package com.mobileagent.agent

/**
 * 复杂任务判定（纯逻辑，可单测）：只有"真的复杂"的任务才弹 3 步计划确认，
 * 简单任务（打开 App、查电量、发消息、翻译一句）绝不打扰。
 *
 * 判定信号：
 * - 明确的多步骤连接词（然后/并且/接着/最后/依次/分别/同时）；
 * - 涉及文件/系统/批量/脚本/开发/部署等改动性工作；
 * - 篇幅较长（用户描述本身很复杂）。
 * 宁可少触发，也不要把"磨叽"带回来。
 */
object TaskComplexity {

    private val SIMPLE_STARTS = listOf(
        "打开", "看一下", "看看", "查一下", "查查", "截图", "翻译", "发消息",
        "打电话", "设个闹钟", "定个闹钟", "电量", "天气", "现在几点", "时间",
        "你好", "hi", "hello", "谢谢",
    )

    private val COMPLEX_KEYWORDS = listOf(
        "项目", "开发", "实现", "重构", "部署", "迁移", "批量", "脚本", "自动化",
        "配置", "安装", "卸载", "修复", "调试", "写一个", "做一个", "做一个",
        "整理", "生成", "导出", "分析", "测试", "权限", "root", "shizuku",
        "文件", "目录", "系统设置", "apk", "终端", "命令",
        // 用户反馈：做软件/游戏/界面这类任务必须按复杂任务处理（会自动选专家档）
        "软件", "app", "游戏", "小游戏", "界面", "页面", "前端", "后端", "小程序", "网站",
        "功能", "模块", "架构", "数据库", "接口",
        "对比", "比较", "调研", "研究", "方案",
    )

    private val MULTI_STEP_WORDS = listOf(
        "然后", "并且", "接着", "最后", "依次", "分别", "同时", "再",
        "先", "之后", "第一步", "第二步",
    )

    /** 开发/构建类"强动词"：出现说明不是"打开 App 看一眼"级别的简单任务。 */
    private val BUILD_VERBS = listOf(
        "开发", "实现", "构建", "编译", "重构", "部署", "移植", "打包",
        "写一个", "做一个", "开发一个", "实现一个",
        // 英文任务同样要识别（用户可能用英文描述需求）
        "develop", "build a", "build an", "implement", "refactor", "compile", "create a game", "make a game",
    )

    /** 开发/构建类"对象"：与强动词同现才判复杂（避免"写一个笑话"被误判）。 */
    private val BUILD_OBJECTS = listOf(
        "app", "软件", "游戏", "项目", "脚本", "页面", "接口", "程序", "apk",
        "android", "安卓", "前端", "后端", "服务", "模块", "界面", "功能", "框架", "应用",
    )

    /**
     * 短句开发任务（如「帮我开发个游戏APP」）必须按复杂任务处理。
     * 用户真机反馈：这句话只有 10 个字，旧逻辑判快速/标准 → 自动档没有子代理，
     * 而同样的需求在专家档里就会派子代理，看起来像"自动档不会用"。
     */
    fun isBuildTask(text: String): Boolean {
        val lower = text.lowercase()
        return BUILD_VERBS.any { lower.contains(it) } && BUILD_OBJECTS.any { lower.contains(it) }
    }

    /**
     * @param attachmentCount 图片/文件附件数：带附件的任务通常需要读内容再处理，偏复杂。
     */
    fun requiresPlan(text: String, attachmentCount: Int = 0): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.startsWith("/")) return false // 技能调用/短指令
        // 开发/构建类任务：哪怕很短，也不是简单任务（必须给足工具与验证）
        if (isBuildTask(t)) return true
        if (t.length < 15) return false
        if (t.startsWith("帮我") && t.length < 25 && attachmentCount == 0) return false

        val lower = t.lowercase()
        val simpleStart = SIMPLE_STARTS.any { lower.startsWith(it) }
        if (simpleStart && t.length < 40 && attachmentCount == 0) return false

        val complexHit = COMPLEX_KEYWORDS.any { lower.contains(it) }
        val multiHit = MULTI_STEP_WORDS.any { lower.contains(it) }

        // 长描述本身就是复杂任务；或"复杂领域词 + 多步/足够长"；或"附件 + 复杂词"
        return t.length >= 90 ||
            (complexHit && (multiHit || t.length >= 40)) ||
            (attachmentCount > 0 && t.length >= 40)
    }
}
