package com.lingji.app.domain.dream

/**
 * 闲聊 / 紧急主动消息的投递时效闸门。
 *
 * 候选文案是模型按「计划说出口的那一刻」写的口吻：凌晨 1 点半生成的「一点了还在熬，明早 8 点别睡过头」
 * 压在池子里到早上 9 点半才推出去，就变成把旧时刻当成现在。AlarmManager 的闹钟在 Doze 与国产 ROM
 * 后台清理下会整小时地偏，应用回到前台的补算（onAppOpened / restoreAll / resumeBlocked）也会隔很久才放行，
 * 所以投递前必须重新核对时间，而不是只校验 24 小时的候选有效期。
 *
 * 锚点是 `deliverAt`（模型请求的发言时刻），不是 `createdAt`（生成时刻）：
 * 每日 04:30 的 dream 完全可以合理地排一条「早上好」到 09:00，若按生成时间判新鲜度，
 * 这类有意排到未来的文案会被全部误杀。判定只用 epoch 毫秒相减，与进程默认时区无关。
 */
object ChatFreshnessPolicy {

    /** 闲聊迟到超过 1 小时即视为过期：口吻已错位，宁可沉默也不发旧稿。 */
    const val CHAT_GRACE_MS = 60L * 60_000

    /** 紧急消息按规则本身就是「时效以小时计」，宽限放到 2 小时；再晚实际后果已经发生，补发只会误导。 */
    const val URGENT_GRACE_MS = 2L * 60 * 60_000

    /**
     * 是否已过期。`plannedAt` 在未来（还没到点）时恒为 false，交给调度等待，不算迟到。
     * 边界按「超过宽限」判定：正好等于宽限仍可投递，免打扰 08:00 结束后几分钟内的补发不受影响。
     */
    fun isStale(plannedAt: Long, now: Long, graceMs: Long = CHAT_GRACE_MS): Boolean = now - plannedAt > graceMs

    /** 迟到多少毫秒，未迟到为 0；用于把丢弃原因写进 notice.result 便于事后取证。 */
    fun lateness(plannedAt: Long, now: Long): Long = (now - plannedAt).coerceAtLeast(0L)
}
