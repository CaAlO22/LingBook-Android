package com.lingji.agent.prompt

/**
 * 哪些记忆类别常驻系统提示词（跨端单一真源）。
 *
 * 档案是用户亲口确认的信息、偏好与事件各有 30 条上限，三类全量注入的量是可控的，
 * 模型不必先检索才不会漏；事实是 `remember` 的兜底类别（默认值就是 fact），
 * 量最大也最杂，留在 50 条上限里按需用 search_memory 检索。
 * 类别标题也在这里定义，避免安卓与桌面各写一套文案。
 */
object MemoryResidency {

    const val PROFILE = "profile"

    /** 常驻类别 → 提示词里的中文标题，按注入顺序排列。 */
    val RESIDENT: List<Pair<String, String>> = listOf(
        PROFILE to "档案",
        "preference" to "偏好",
        "event" to "事件"
    )

    /**
     * 归到 `<long_term_memory>` 里按类别分组的非档案部分。
     * 档案单独成段（`<user_profile>`），因为它是「用户确认过」这一档，措辞上要区别于推断出来的偏好与事件。
     */
    val GROUPED: List<Pair<String, String>> = RESIDENT.filter { it.first != PROFILE }

    /** 从 category → content 的清单里取出某类别的条目，保持平台给出的顺序。 */
    fun entriesOf(memories: List<Pair<String, String>>, category: String): List<String> =
        memories.filter { it.first == category }.map { it.second }

    /** 分组段里是否有条目可注入。 */
    fun hasGrouped(memories: List<Pair<String, String>>): Boolean =
        GROUPED.any { entriesOf(memories, it.first).isNotEmpty() }
}
