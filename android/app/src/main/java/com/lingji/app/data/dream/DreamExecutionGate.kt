package com.lingji.app.data.dream

import kotlinx.coroutines.sync.Mutex
import javax.inject.Inject
import javax.inject.Singleton

/** nightly 与 weekly deep_sleep 共用执行互斥，避免两份模型快照并发写习惯。 */
@Singleton
class DreamExecutionGate @Inject constructor() {
    val mutex = Mutex()
}
