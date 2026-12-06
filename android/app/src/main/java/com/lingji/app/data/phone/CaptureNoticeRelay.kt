package com.lingji.app.data.phone

/**
 * 「读屏已关闭」这句话的待投递队列（进程内单例）。
 *
 * 为什么不是一个注入的单例：写入方是 [ScreenCaptureService] 的会话收尾路径与
 * [ScreenCaptureManager] 的判定路径，读取方是 [com.lingji.app.data.agent.AndroidToolProvider]
 * （agent / 子代理 / 工作流节点工具执行的共同入口）。三处都拿得到静态对象，
 * 做成注入要把构造牵进正在被其他改动占用的文件，理由与 `DeviceOperationTracker` 一样。
 *
 * 语义刻意做成**一次性、只留最新一条**：这段话是给模型的，重复投递只会让它以为又发生了一次关闭；
 * 而排队多条不同来源的话（先「系统收回」再「用户取消」）反而会把真正的原因埋掉。
 * 同一次关闭（来源 + 显示代次相同）由 [CaptureAvailabilityPolicy.shouldNotify] 去重。
 */
internal object CaptureNoticeRelay {

    private val lock = Object()

    @Volatile
    private var pending: String? = null

    @Volatile
    private var lastKey: String? = null

    /**
     * 登记一条关闭事实。
     *
     * @param key 去重键（见 [CaptureAvailabilityPolicy.noticeKey]），null 表示这条不必通知
     * @return true 表示确实入队了（新一次关闭），false 表示被去重掉
     */
    fun offer(key: String?, text: String?): Boolean {
        if (key == null || text.isNullOrBlank()) return false
        synchronized(lock) {
            if (!CaptureAvailabilityPolicy.shouldNotify(lastKey, key)) return false
            lastKey = key
            pending = text
        }
        return true
    }

    /** 取走待投递的话并清空；下一次工具结果就不再重复带它。 */
    fun drain(): String? = synchronized(lock) {
        val text = pending
        pending = null
        text
    }

    /** 只看不取，供日志与单测。 */
    fun peek(): String? = pending

    /** 会话恢复正常：把没来得及投递的话丢掉，别让模型事后收到一条已经过期的「已关闭」。 */
    fun clearForSession() = synchronized(lock) {
        pending = null
        lastKey = null
    }
}
