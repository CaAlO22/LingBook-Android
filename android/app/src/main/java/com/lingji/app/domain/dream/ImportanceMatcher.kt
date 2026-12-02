package com.lingji.app.domain.dream

/** 本地粗筛：只决定是否提前触发一次 dream，不尝试理解完整语义。 */
object ImportanceMatcher {
    private val timePattern = Regex(
        "(今天|今晚|明早|明晚|明天|后天|大后天|下周|下个月|下下个月|周[一二三四五六日天]|" +
            "\\d{1,2}\\s*[月号]|\\d{1,2}[:：]\\d{2}|截止|到期|之前|别忘了|提醒我|必须|立刻|马上|尽快)"
    )
    private val emotionWords = listOf(
        "崩溃", "焦虑", "难受", "受不了", "绝望", "生气", "愤怒", "害怕", "恐惧", "担心",
        "紧张", "烦躁", "崩溃了", "大哭", "开心", "高兴", "兴奋", "激动", "成功", "失败",
        "分手", "吵架", "生病", "住院", "手术", "面试", "考试", "提交", "付款", "预约"
    )

    fun isImportant(text: String): Boolean = timePattern.containsMatchIn(text) ||
        emotionWords.any { text.contains(it, ignoreCase = true) }
}
