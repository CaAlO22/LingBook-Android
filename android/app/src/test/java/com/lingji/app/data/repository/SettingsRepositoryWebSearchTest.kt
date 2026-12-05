package com.lingji.app.data.repository

import com.lingji.app.data.db.dao.ModelConfigDao
import com.lingji.app.data.db.dao.SettingsDao
import com.lingji.app.data.db.dao.SyncTombstoneDao
import com.lingji.app.data.db.entities.ModelConfigEntity
import com.lingji.app.data.db.entities.SettingsEntity
import com.lingji.app.data.search.WebSearchConfigStore
import com.lingji.app.domain.model.APIProvider
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.ModelConfig
import com.lingji.app.domain.model.ThinkingLevel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索开关怎么进 [AISettings]：读时从 SharedPreferences 合并，写时不进 Room。
 *
 * 数据库版本由并行的 Notebook 会话独占，本功能一律不碰 schema，
 * 因此这里同时守住「保存设置不会把搜索字段写进 settings 表」。
 */
class SettingsRepositoryWebSearchTest {

    private val settingsDao = mockk<SettingsDao>(relaxed = true)
    private val modelConfigDao = mockk<ModelConfigDao>(relaxed = true)
    private val tombstoneDao = mockk<SyncTombstoneDao>(relaxed = true)
    private val store = mockk<WebSearchConfigStore>(relaxed = true)

    private fun repository() = SettingsRepository(settingsDao, modelConfigDao, tombstoneDao, store)

    private val deepseekConfig = ModelConfigEntity(
        id = "ds",
        alias = "DeepSeek",
        provider = APIProvider.DEEPSEEK.name,
        baseUrl = "https://api.deepseek.com",
        apiKey = "sk-from-deepseek-config",
        modelName = "deepseek-flash",
        thinkingLevel = ThinkingLevel.OFF.name,
        createdAt = 0L,
        updatedAt = 0L
    )

    /** 让 mock 走真实策略：有 DeepSeek 配置就复用它的 Key。 */
    private fun stubStore(enabled: Boolean, customKey: String = "") {
        every { store.enabled } returns enabled
        every { store.resolveApiKey(any()) } answers {
            val configs = firstArg<List<ModelConfig>>()
            configs.firstOrNull { it.provider == APIProvider.DEEPSEEK && it.apiKey.isNotBlank() }?.apiKey
                ?: customKey.takeIf { it.isNotBlank() }
        }
    }

    @Test
    fun readsToggleAndReusedKeyFromStore() = runBlocking {
        stubStore(enabled = true)
        coEvery { settingsDao.getSettingsOnce() } returns SettingsEntity(primaryModelId = "ds")
        coEvery { modelConfigDao.getModelConfigsOnce() } returns listOf(deepseekConfig)

        val settings = repository().getSettingsOnce()

        assertTrue(settings.webSearchEnabled)
        assertEquals("sk-from-deepseek-config", settings.webSearchApiKey)
    }

    @Test
    fun emptyStoreKeepsSettingsOffWithoutAnyRoomColumn() = runBlocking {
        stubStore(enabled = false)
        coEvery { settingsDao.getSettingsOnce() } returns SettingsEntity(primaryModelId = "ds")
        coEvery { modelConfigDao.getModelConfigsOnce() } returns listOf(deepseekConfig)

        val settings = repository().getSettingsOnce()

        // 表里有 DeepSeek Key，但开关在 SharedPreferences 里是关的
        assertFalse(settings.webSearchEnabled)
    }

    @Test
    fun savingSettingsDoesNotPersistSearchFieldsToRoom() = runBlocking {
        stubStore(enabled = false)
        val captured = slot<SettingsEntity>()
        coEvery { settingsDao.upsert(capture(captured)) } returns Unit

        repository().save(
            AISettings(
                primaryModelId = "ds",
                webSearchEnabled = true,
                webSearchApiKey = "sk-should-not-be-persisted"
            )
        )

        // slot 被填充即说明 upsert 发生了；下面的相等断言同时说明搜索字段没有进实体
        assertEquals(SettingsEntity(primaryModelId = "ds"), captured.captured)
    }
}
