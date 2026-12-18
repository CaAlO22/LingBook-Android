package com.lingji.app.data.sync

import android.content.Context
import com.lingji.app.domain.model.toAISettings
import android.os.SystemClock
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.remote.sync.SyncApi
import com.lingji.app.data.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 只有共享素材的设备需要协调。单独同步模型或访问令牌不改变单机模式。 */
val SyncConfig.coordinatesAgent: Boolean get() = syncNotes || syncChat || syncWorkflows

data class AgentLeaseStatus(
    val owner: String = "",
    val label: String = "",
    val local: Boolean = false,
    val preferred: String = "",
    val expiresElapsed: Long = 0,
    val unavailable: Boolean = false
)

@Singleton
class AgentLeaseClient @Inject constructor(
    @ApplicationContext context: Context,
    private val config: SyncConfigStore,
    private val api: SyncApi,
    private val settings: SettingsRepository
) {
    // deviceId 允许用户复制。安装实例 ID 既不跟随同步，也不进入 Android 云备份。
    val instance by lazy {
        val file = File(context.noBackupFilesDir, "agent-instance")
        file.takeIf { it.isFile }?.readText()?.takeIf { it.length == 36 }
            ?: UUID.randomUUID().toString().also { file.writeText(it) }
    }
    private val mutableStatus = MutableStateFlow(AgentLeaseStatus())
    val status = mutableStatus.asStateFlow()

    suspend fun eligible(): Boolean {
        if (!config.allowAgent) return false
        val current = settings.getSettingsOnce()
        if (!current.dreamEnabled) return false
        val assistant = current.assistantModel?.toAISettings(current.agentTemperature)
        return listOfNotNull(current, assistant).any {
            it.apiKey.isNotBlank() && it.baseUrl.isNotBlank() && it.modelName.isNotBlank()
        }
    }

    fun elapsedNow() = SystemClock.elapsedRealtime()

    fun request(op: String) = JsonObject().apply {
        addProperty("label", android.os.Build.MODEL.orEmpty().take(48))
        addProperty("instance", instance)
        addProperty("op", op)
    }

    fun received(reply: JsonObject?) {
        mutableStatus.value = if (reply == null) AgentLeaseStatus(unavailable = true) else AgentLeaseStatus(
            owner = reply["owner"]?.asString.orEmpty(),
            label = reply["label"]?.asString.orEmpty(),
            local = reply["active"]?.asBoolean == true,
            preferred = reply["preferred"]?.asString.orEmpty(),
            expiresElapsed = SystemClock.elapsedRealtime() +
                ((reply["until"]?.asLong ?: 0) - (reply["serverTime"]?.asLong ?: 0)).coerceAtLeast(0)
        )
    }

    suspend fun command(
        target: SyncConfig,
        request: JsonObject,
        changes: JsonObject = JsonObject(),
        deletions: JsonArray = JsonArray()
    ): JsonObject = withContext(Dispatchers.IO) {
        check(target.isValid && target == config.loadConfig())
        api.agent(target.baseUrl, target.token, JsonObject().apply {
            addProperty("deviceId", config.deviceId)
            addProperty("schemaVersion", SyncProtocol.SCHEMA_VERSION)
            // 这里不拉普通变更，也不推进本地 lastRev。
            addProperty("lastRev", Long.MAX_VALUE)
            add("agent", request)
            add("changes", changes)
            add("tombstones", deletions)
        })
    }
}
