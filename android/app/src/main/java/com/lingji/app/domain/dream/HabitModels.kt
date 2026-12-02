package com.lingji.app.domain.dream

data class HabitStatementRevision(
    val id: String,
    val statement: String,
    val triggerJson: String,
    val revisedAt: Long,
    val actor: String
)

data class HabitProposalError(
    val code: String,
    val message: String,
    val suggestion: String,
    val candidates: List<HabitIdentityCandidate> = emptyList()
)

data class HabitApplyResult(
    val applied: Int,
    val errors: List<HabitProposalError> = emptyList()
)

/** 事务内闸门拒绝；调用方回滚后可用结构化错误请求模型修复一次。 */
class HabitProposalException(val errors: List<HabitProposalError>) :
    IllegalStateException("习惯提案未通过应用闸门")
