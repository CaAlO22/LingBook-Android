package com.lingji.app.data.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 「助理此刻有没有真的动手机」的全局来源。
 *
 * 由 [com.lingji.app.data.agent.AndroidToolProvider.executeTool] 在工具执行前后成对登记，
 * [AgentRunNotifier] 订阅它来决定通知栏文案。做成进程内单例而不是塞进
 * [AgentRunStatusStore]：工具执行点由三处各自构造的 provider 共用，
 * 走参数注入要改到 WorkflowRunner 等正在被其他改动占用的文件。
 */
object DeviceOperationTracker {

    private val ledger = DeviceOperationLedger()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var settleJob: Job? = null

    private val _operating = MutableStateFlow(false)

    /** true = 有设备工具在飞，或刚结束还处在空档期内。 */
    val operating: StateFlow<Boolean> = _operating.asStateFlow()

    /** 该工具名是否会被统计为设备操作（供调用方快速短路）。 */
    fun tracks(name: String): Boolean = AgentNotificationPolicy.isDeviceTool(name)

    @Synchronized
    fun begin(name: String) {
        ledger.begin(name)
        settleJob?.cancel()
        settleJob = null
        publish()
    }

    @Synchronized
    fun end(name: String) {
        ledger.end(name)
        publish()
        scheduleSettle()
    }

    /** 运行结束/服务解绑：把上一轮的尾巴清掉，别让它影响下一次运行的文案。 */
    @Synchronized
    fun reset() {
        settleJob?.cancel()
        settleJob = null
        ledger.reset()
        publish()
    }

    /**
     * 空档期到点后主动重算一次。
     *
     * 不这样做的话，「最后一次点击结束 + 模型不再吐 token」时状态流没有新事件，
     * 通知会一直停在「正在操作手机」。
     */
    private fun scheduleSettle() {
        val wait = ledger.msUntilSettled()
        if (wait <= 0L || wait == Long.MAX_VALUE) return
        settleJob = scope.launch {
            delay(wait + GRACE_MS)
            synchronized(this@DeviceOperationTracker) { publish() }
        }
    }

    private fun publish() {
        _operating.value = ledger.isOperating()
    }

    private const val GRACE_MS = 50L
}
