package com.lingji.app.data.dream

import android.util.Log
import androidx.room.InvalidationTracker
import com.lingji.app.data.db.LingjiDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** 用 Room 失效通知覆盖所有内容写入点，避免在每个 Repository 手工插桩。 */
@Singleton
class DreamTriggerObserver @Inject constructor(
    private val database: LingjiDatabase,
    private val scheduler: DreamScheduler
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            callbackFlow {
                val observer = object : InvalidationTracker.Observer(TABLES) {
                    override fun onInvalidated(tables: Set<String>) {
                        trySend(Unit)
                    }
                }
                database.invalidationTracker.addObserver(observer)
                trySend(Unit) // 显式基线，随后由 drop(1) 忽略
                awaitClose { database.invalidationTracker.removeObserver(observer) }
            }
                .drop(1) // 首次集合是基线，不把进程启动当成一次内容变更
                .conflate()
                .collect {
                    runCatching { scheduler.onContentChanged() }
                        .onFailure { Log.w("DreamTrigger", "schedule dream failed", it) }
                }
        }
    }

    companion object {
        private val TABLES = arrayOf(
            "subjects",
            "notebook_pages",
            "fragments",
            "home_fragments",
            "todo_items",
            "home_messages",
            "agent_workflows",
            "workflow_runs",
            "workflow_run_messages"
        )
    }
}
