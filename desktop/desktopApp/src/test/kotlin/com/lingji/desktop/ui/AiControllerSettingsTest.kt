package com.lingji.desktop.ui

import com.lingji.core.model.ModelConfig
import com.lingji.core.model.APIProvider
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class AiControllerSettingsTest {
    @TempDir lateinit var dir: File
    private lateinit var db: LingjiDesktopDb
    private lateinit var repo: SettingsRepository
    private lateinit var ai: AiController
    private lateinit var scope: CoroutineScope

    @BeforeEach fun setup() {
        db = LingjiDesktopDb(File(dir, "settings.db"))
        repo = SettingsRepository(db)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        ai = AiController(repo, scope = scope)
    }

    @AfterEach fun close() { scope.cancel(); db.close() }

    private fun model(name: String) = repo.saveModelConfig(ModelConfig(alias = name,
        baseUrl = "http://127.0.0.1:18882/v1", modelName = "settings-$name", apiKey = "env:FIXTURE_KEY"))

    @Test fun `draft edits and cancelled edits never change the active model`() {
        val selected = model("primary")
        ai.selectPrimary(selected.id)
        ai.editModel(selected)
        ai.updateModelDraft(selected.copy(modelName = "changed", apiKey = "literal-fixture-key"))
        assertEquals("settings-primary", ai.settings.modelName)
        assertEquals("env:FIXTURE_KEY", ai.settings.apiKey)
        ai.cancelModelEdit()
        assertNull(ai.state.value.modelDraft)
        assertEquals(selected.id, ai.settings.primaryModelId)
        assertEquals(selected, repo.modelConfigs().single())
    }

    @Test fun `invalid model name and credential bearing URL keep the draft without changing storage`() {
        val selected = model("primary")
        ai.selectPrimary(selected.id)
        ai.editModel(selected)
        ai.updateModelDraft(selected.copy(modelName = ""))
        ai.saveModelDraft()
        assertNotNull(ai.state.value.modelDraft)
        assertTrue(ai.state.value.testResult!!.startsWith("保存失败"))
        ai.updateModelDraft(selected.copy(baseUrl = "https://secret@example.test/v1"))
        ai.saveModelDraft()
        assertNotNull(ai.state.value.modelDraft)
        assertEquals(selected, repo.modelConfigs().single())
    }

    @Test fun `saved edit retains selection and exposes the selected assistant to the runtime`() {
        val first = model("primary")
        val second = model("assistant")
        ai.selectPrimary(first.id)
        ai.selectAssistant(second.id)
        ai.editModel(second)
        ai.updateModelDraft(second.copy(provider = APIProvider.DEEPSEEK, modelName = "edited"))
        ai.saveModelDraft()
        assertNull(ai.state.value.modelDraft)
        assertEquals(first.id, ai.settings.primaryModelId)
        assertEquals("edited", ai.settings.assistantModel?.modelName)
        assertEquals(APIProvider.DEEPSEEK, ai.settings.assistantModel?.provider)
        assertEquals("env:FIXTURE_KEY", ai.settings.assistantModel?.apiKey)
    }

    @Test fun `deleting selected model clears runtime key without choosing another model`() {
        val first = model("primary")
        model("unselected")
        ai.selectPrimary(first.id)
        ai.selectAssistant(first.id)
        ai.deleteModel(first.id)
        assertEquals("", ai.settings.apiKey)
        assertEquals("", ai.settings.primaryModelId)
        assertNull(ai.settings.assistantModel)
        assertEquals(1, ai.state.value.models.size)
    }

    @Test fun `late editor cannot resurrect a remotely removed model`() {
        val selected = model("primary")
        ai.selectPrimary(selected.id)
        ai.editModel(selected)
        repo.deleteModelConfig(selected.id)
        ai.saveModelDraft()
        assertTrue(repo.modelConfigs().isEmpty())
        assertNotNull(ai.state.value.modelDraft)
        assertTrue(ai.state.value.testResult!!.contains("已被删除"))
        ai.refreshModels()
        assertEquals("", ai.settings.apiKey)
    }

    @Test fun `refresh clears balance results after model edit or deletion`() = kotlinx.coroutines.runBlocking {
        val config = repo.saveModelConfig(model("balance").copy(provider = APIProvider.DEEPSEEK, apiKey = ""))
        ai.refreshModels()
        ai.queryBalance(config)
        kotlinx.coroutines.withTimeout(5000) { while (ai.state.value.balanceLoadingId != null) kotlinx.coroutines.delay(10) }
        assertTrue(ai.state.value.balanceTexts.containsKey(config.id))
        ai.refreshModels()
        assertTrue(ai.state.value.balanceTexts.containsKey(config.id))
        repo.saveModelConfig(config.copy(apiKey = "changed-fixture"))
        ai.refreshModels()
        assertFalse(ai.state.value.balanceTexts.containsKey(config.id))
        ai.queryBalance(config)
        kotlinx.coroutines.withTimeout(5000) { while (ai.state.value.balanceLoadingId != null) kotlinx.coroutines.delay(10) }
        repo.deleteModelConfig(config.id)
        ai.refreshModels()
        assertTrue(ai.state.value.balanceTexts.isEmpty())
    }

    @Test fun `newly saved configuration does not silently become primary`() {
        ai.editModel()
        val draft = ai.state.value.modelDraft!!
        ai.updateModelDraft(draft.copy(modelName = "fixture", baseUrl = "http://127.0.0.1:18882/v1", apiKey = "\${FIXTURE_KEY}"))
        ai.saveModelDraft()
        assertNull(ai.state.value.modelDraft)
        assertEquals("", ai.settings.primaryModelId)
        assertEquals("\${FIXTURE_KEY}", repo.modelConfigs().single().apiKey)
    }
}
