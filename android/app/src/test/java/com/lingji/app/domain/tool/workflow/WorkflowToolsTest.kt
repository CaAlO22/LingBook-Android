package com.lingji.app.domain.tool.workflow

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.port.WorkflowAssetStore
import com.lingji.agent.port.WorkflowLauncher
import com.lingji.agent.port.WorkflowRunStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.tool.Tool
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.agent.workflow.WorkflowTools
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowToolsTest {

    @Test
    fun runWorkflow_passesSharedInputAndResolvedImagesToLauncher() = runTest {
        val store = mockk<WorkflowStore>()
        val workflow = Workflow(
            id = "w1",
            name = "签到",
            description = "打开应用签到",
            createdAt = 1L,
            updatedAt = 1L
        )
        coEvery { store.byId("w1") } returns workflow
        val launched = mutableListOf<Triple<String, String, List<String>>>()
        val launcher = object : WorkflowLauncher {
            override suspend fun start(
                workflowId: String,
                input: String,
                inputImages: List<String>,
                announce: Boolean,
                origin: WorkflowRunOrigin,
                originRef: String?
            ): String {
                launched += Triple(workflowId, input, inputImages)
                return "run1"
            }
        }
        val imageStore = InMemoryImageStore().apply {
            addImages(listOf("data:image/png;base64,img"))
        }
        val tool = WorkflowTools.create(
            store = store,
            runs = mockk<WorkflowRunStore>(),
            launcher = launcher,
            imageStore = imageStore
        ).first { it.name == "run_workflow" }
        val params = JsonObject().apply {
            addProperty("id", "w1")
            addProperty("input", "分享原文")
            add("image_numbers", JsonArray().apply { add(1) })
        }

        val result = tool.execute(params)

        assertTrue(result.contains("\"run_id\":\"run1\""))
        assertEquals(1, launched.size)
        assertEquals("w1", launched[0].first)
        assertEquals("分享原文", launched[0].second)
        assertEquals(listOf("data:image/png;base64,img"), launched[0].third)
    }

    @Test
    fun loadWorkflow_returnsNodeIdAndImageRefs() = runTest {
        val store = FakeStore(node(withImage = true))
        val imageStore = InMemoryImageStore()
        val tool = tools(store, imageStore = imageStore).first { it.name == "load_workflow" }

        val result = tool.execute(JsonObject().apply { addProperty("id", "w1") })

        assertTrue(result.contains("\"id\":\"n1\""))
        assertTrue(result.contains("\"image_count\":1"))
        assertTrue(result.contains("\"n1#0\""))
        // 图示不再是光秃秃的占位：编号写进正文，原图进 image_numbers
        assertTrue(result.contains("〔图示#1〕"))
        assertTrue(result.contains("\"image_numbers\":[1]"))
        assertEquals("data:image/png;base64,AAAA", imageStore.getImage(1))
        assertFalse(result.contains("base64,AAAA")) // 返回体本身不夹带 base64，只给编号
    }

    @Test
    fun loadWorkflow_assetRefIsReturnedAsIs() = runTest {
        val store = FakeStore(node(withImage = false, assetImage = true))
        val tool = tools(store).first { it.name == "load_workflow" }

        val result = tool.execute(JsonObject().apply { addProperty("id", "w1") })

        assertTrue(result.contains("\"image_count\":1"))
        assertTrue(result.contains("lingji://img/a1.jpg"))
        // 没有资产库（assets=null）时读不到文件：如实标未附图，不冒充、也不截断
        assertTrue(result.contains("〔图示1·未附图〕"))
        assertFalse(result.contains("image_numbers"))
        assertTrue(result.contains("\"image_omitted\":1"))
        assertFalse(result.contains("data:image"))
    }

    @Test
    fun loadWorkflow_assetRefResolvedIntoAttachment() = runTest {
        val assets = FakeAssets()
        assets.save("w1", "data:image/jpeg;base64,FILE")
        val store = FakeStore(node(withImage = false, assetImage = true), assets = assets)
        val imageStore = InMemoryImageStore()
        val tool = tools(store, assets, imageStore).first { it.name == "load_workflow" }

        val result = tool.execute(JsonObject().apply { addProperty("id", "w1") })

        assertTrue(result.contains("〔图示#1〕"))
        assertEquals("data:image/jpeg;base64,FILE", imageStore.getImage(1))
        assertFalse(result.contains("base64,FILE"))
    }

    @Test
    fun patchSingleField_keepsMarkdownAndImages() = runTest {
        val store = FakeStore(node(withImage = true))
        val tool = tools(store).first { it.name == "update_workflow" }
        val params = JsonObject().apply {
            addProperty("id", "w1")
            add("nodes", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("id", "n1")
                    addProperty("name", "改名后的节点")
                })
            })
        }

        val result = tool.execute(params)

        assertTrue(result.contains("\"success\":true"))
        val saved = store.nodesMap.getValue("n1")
        assertEquals("改名后的节点", saved.name)
        assertTrue(saved.markdown.contains("data:image/png;base64,AAAA"))
        assertEquals(1, com.lingji.agent.workflow.WorkflowMarkdown.parse(saved.markdown).images.size)
    }

    @Test
    fun patchDroppingImage_isRejectedWithoutAllowFlag() = runTest {
        val store = FakeStore(node(withImage = true))
        val tool = tools(store).first { it.name == "update_workflow" }
        val params = JsonObject().apply {
            addProperty("id", "w1")
            add("nodes", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("id", "n1")
                    addProperty("markdown", markdown(withImage = false))
                })
            })
        }

        val result = tool.execute(params)

        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("图示"))
        assertTrue(store.nodesMap.getValue("n1").markdown.contains("data:image/png;base64,AAAA"))
    }

    @Test
    fun patchDroppingImage_allowedWhenExplicitlyRequested() = runTest {
        val store = FakeStore(node(withImage = true))
        val tool = tools(store).first { it.name == "update_workflow" }
        val params = JsonObject().apply {
            addProperty("id", "w1")
            addProperty("allow_image_removal", true)
            add("nodes", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("id", "n1")
                    addProperty("markdown", markdown(withImage = false))
                })
            })
        }

        val result = tool.execute(params)

        assertTrue(result.contains("\"success\":true"))
        val saved = store.nodesMap.getValue("n1")
        assertFalse(saved.markdown.contains("data:image"))
        assertEquals(0, com.lingji.agent.workflow.WorkflowMarkdown.parse(saved.markdown).images.size)
    }

    @Test
    fun patchWithImageRef_backfillsOriginalImage() = runTest {
        val store = FakeStore(node(withImage = true))
        val tool = tools(store).first { it.name == "update_workflow" }
        val params = JsonObject().apply {
            addProperty("id", "w1")
            add("nodes", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("id", "n1")
                    addProperty("markdown", markdown(withImage = false))
                    add("image_refs", JsonArray().apply { add("n1#0") })
                })
            })
        }

        val result = tool.execute(params)

        assertTrue(result.contains("\"success\":true"))
        val saved = store.nodesMap.getValue("n1")
        assertTrue(saved.markdown.contains("data:image/png;base64,AAAA"))
        assertEquals(1, com.lingji.agent.workflow.WorkflowMarkdown.parse(saved.markdown).images.size)
    }

    @Test
    fun saveWorkflow_imageNumberStoredAsAssetRef() = runTest {
        val store = FakeStore()
        val assets = FakeAssets()
        val imageStore = InMemoryImageStore().apply {
            addImages(listOf("data:image/png;base64,AAAA"))
        }
        val tool = WorkflowTools.create(
            store = store,
            runs = mockk<WorkflowRunStore> { coEvery { active() } returns emptyList() },
            launcher = unusedLauncher(),
            imageStore = imageStore,
            assets = assets
        ).first { it.name == "save_workflow" }
        val params = JsonObject().apply {
            addProperty("name", "新签到")
            addProperty("description", "打开应用签到")
            add("nodes", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("name", "签到")
                    addProperty("markdown", markdown(withImage = false))
                    add("image_numbers", JsonArray().apply { add(1) })
                })
            })
        }

        val result = tool.execute(params)

        assertTrue(result.contains("\"node_count\":1"))
        assertEquals(1, assets.saved.size)
        val saved = store.nodesMap.values.single()
        assertTrue(saved.markdown.contains("lingji://img/a1.jpg"))
        assertFalse(saved.markdown.contains("data:image"))
    }

    @Test
    fun patchWithAssetRef_passesThroughAndKeepsImage() = runTest {
        val store = FakeStore(node(withImage = false, assetImage = true))
        val tool = tools(store, store.assets).first { it.name == "update_workflow" }
        val params = JsonObject().apply {
            addProperty("id", "w1")
            add("nodes", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("id", "n1")
                    addProperty("markdown", markdown(withImage = false))
                    add("image_refs", JsonArray().apply { add("lingji://img/a1.jpg") })
                })
            })
        }

        val result = tool.execute(params)

        assertTrue(result.contains("\"success\":true"))
        assertEquals(1, com.lingji.agent.workflow.WorkflowMarkdown.parse(store.nodesMap.getValue("n1").markdown).images.size)
        assertEquals(emptyList<String>(), store.assets.deleted)
    }

    @Test
    fun assetImageRemoval_deletesFileOnlyWhenAllowed() = runTest {
        val assets = FakeAssets()
        val store = FakeStore(node(withImage = false, assetImage = true), assets = assets)
        val tool = tools(store, assets).first { it.name == "update_workflow" }
        fun params(allow: Boolean) = JsonObject().apply {
            addProperty("id", "w1")
            if (allow) addProperty("allow_image_removal", true)
            add("nodes", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("id", "n1")
                    addProperty("markdown", markdown(withImage = false))
                })
            })
        }

        val rejected = tool.execute(params(allow = false))
        assertTrue(rejected.startsWith("Error:"))
        assertEquals(emptyList<String>(), assets.deleted)

        val accepted = tool.execute(params(allow = true))
        assertTrue(accepted.contains("\"success\":true"))
        assertEquals(listOf("lingji://img/a1.jpg"), assets.deleted)
    }

    @Test
    fun deleteWorkflow_cleansAssetDirectory() = runTest {
        val assets = FakeAssets()
        val store = FakeStore(node(withImage = false, assetImage = true), assets = assets)
        val tool = tools(store, assets).first { it.name == "delete_workflow" }

        val result = tool.execute(JsonObject().apply { addProperty("id", "w1") })

        assertTrue(result.contains("\"deleted\":true"))
        assertEquals(listOf("w1"), assets.deletedWorkflows)
    }

    private fun node(withImage: Boolean, assetImage: Boolean = false) = WorkflowNode(
        id = "n1",
        workflowId = "w1",
        orderIndex = 0,
        name = "签到",
        markdown = markdown(withImage, assetImage),
        createdAt = 1L,
        updatedAt = 1L
    )

    private fun markdown(withImage: Boolean, assetImage: Boolean = false): String = buildString {
        append("#描述\n打开应用签到\n#代理者\n手机操作\n#操作与结束条件\n点击签到\n#下个节点名称\n结束")
        if (withImage) append("\n![图示](data:image/png;base64,AAAA)")
        if (assetImage) append("\n![图示](lingji://img/a1.jpg)")
    }

    private fun tools(
        store: WorkflowStore,
        assets: WorkflowAssetStore? = null,
        imageStore: InMemoryImageStore = InMemoryImageStore()
    ): List<Tool> {
        return WorkflowTools.create(
            store = store,
            runs = mockk<WorkflowRunStore> { coEvery { active() } returns emptyList() },
            launcher = unusedLauncher(),
            imageStore = imageStore,
            assets = assets
        )
    }

    private fun unusedLauncher() = object : WorkflowLauncher {
        override suspend fun start(
            workflowId: String,
            input: String,
            inputImages: List<String>,
            announce: Boolean,
            origin: WorkflowRunOrigin,
            originRef: String?
        ): String = "run1"
    }

    /** 内存版资产库：记录引用、内容与删除动作。 */
    private class FakeAssets : WorkflowAssetStore {
        val saved = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val deletedWorkflows = mutableListOf<String>()
        private val contents = mutableMapOf<String, String>()

        override suspend fun save(workflowId: String, dataUri: String): String {
            val ref = "lingji://img/a${saved.size + 1}.jpg"
            saved += ref
            contents[ref] = dataUri
            return ref
        }

        override suspend fun read(workflowId: String, ref: String): String? = contents[ref]

        override suspend fun deleteWorkflow(workflowId: String) {
            deletedWorkflows += workflowId
            contents.clear()
        }

        override suspend fun delete(workflowId: String, ref: String) {
            deleted += ref
            contents.remove(ref)
        }
    }

    /** 内存版 WorkflowStore，验证 patch 后的落库结果。 */
    private class FakeStore(
        private vararg val initialNodes: WorkflowNode,
        val assets: FakeAssets = FakeAssets()
    ) : WorkflowStore {
        val workflows = mutableMapOf(
            "w1" to Workflow("w1", "签到", "打开应用签到", 1L, 1L)
        )
        val nodesMap = initialNodes.associateBy { it.id }.toMutableMap()

        override suspend fun all() = workflows.values.toList()
        override suspend fun byId(id: String) = workflows[id]
        override suspend fun byName(name: String) = workflows.values.firstOrNull { it.name == name }
        override suspend fun nodes(workflowId: String) =
            nodesMap.values.filter { it.workflowId == workflowId }.sortedBy { it.orderIndex }
        override suspend fun nodeById(nodeId: String) = nodesMap[nodeId]
        override suspend fun insert(workflow: Workflow) { workflows[workflow.id] = workflow }
        override suspend fun update(id: String, name: String, description: String, updatedAt: Long) {
            workflows[id]?.let { workflows[id] = it.copy(name = name, description = description, updatedAt = updatedAt) }
        }
        override suspend fun delete(id: String) {
            workflows.remove(id)
            nodesMap.values.removeIf { it.workflowId == id }
        }
        override suspend fun insertNode(node: WorkflowNode) { nodesMap[node.id] = node }
        override suspend fun updateNode(node: WorkflowNode) { nodesMap[node.id] = node }
        override suspend fun deleteNodes(workflowId: String) {
            nodesMap.values.removeIf { it.workflowId == workflowId }
        }
    }
}
