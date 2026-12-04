package com.lingji.core.agent.computeruse

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.agent.computeruse.CachedPointerFrame
import com.lingji.agent.computeruse.ClickTool
import com.lingji.agent.computeruse.IndexResolution
import com.lingji.agent.computeruse.PageSummary
import com.lingji.agent.computeruse.PointerBounds
import com.lingji.agent.computeruse.PointerDevice
import com.lingji.agent.computeruse.PointerFrame
import com.lingji.agent.computeruse.PointerHit
import com.lingji.agent.computeruse.PreClickTool
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.tool.paramInt
import com.lingji.agent.tool.paramString
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 共享点击体系的行为回归：吸附、缓存回放、页面信息，且不包含任何运行时像素差/自动判定。
 */
class PointerToolsTest {

    private val gson = Gson()

    private class FakeDevice : PointerDevice {
        var vision = true
        var ready: String? = null
        var hit: PointerHit? = PointerHit("确定", PointerBounds(100, 200, 300, 260))
        var indexHit: PointerHit? = null
        var indexError: String? = null
        var page = PageSummary("设置", "com.android.settings.Settings", listOf("WLAN", "蓝牙"))
        var frame = PointerFrame("data:image/jpeg;base64,UkVQTEFZ", 720, 1600, 1080, 2400)
        var cached: CachedPointerFrame? = null
        var replayFrame: PointerFrame? = null
        val clicks = mutableListOf<Pair<Int, Int>>()

        override suspend fun supportsVision(): Boolean = vision
        override fun readyError(): String? = ready
        override fun toScreenX(imageX: Int): Int = imageX * 3 / 2
        override fun toScreenY(imageY: Int): Int = imageY * 3 / 2
        override fun resolveIndex(index: Int): IndexResolution = IndexResolution(indexHit, indexError)
        override fun hitTest(screenX: Int, screenY: Int): PointerHit? = hit
        override suspend fun captureFrame(): PointerFrame = frame
        override suspend fun captureMarkedFrame(screenX: Int, screenY: Int): PointerFrame = frame
        override suspend fun cachedMarkedFrame(): CachedPointerFrame? = cached?.let {
            CachedPointerFrame(replayFrame ?: it.frame, it.landingX, it.landingY, it.hit)
        }
        override fun cacheBeforeClick(frame: PointerFrame?, landingX: Int, landingY: Int, hit: PointerHit?) {
            if (frame != null) cached = CachedPointerFrame(frame, landingX, landingY, hit)
        }
        override suspend fun click(index: Int?, hit: PointerHit?, screenX: Int, screenY: Int): Boolean {
            clicks.add(screenX to screenY)
            return true
        }
        override suspend fun pageSummary(): PageSummary = page
    }

    private fun JsonObject.obj(key: String): JsonObject = getAsJsonObject(key)

    @Test
    fun coordinateClick_snapsToHitNodeCenter_andReturnsPage() = runBlocking {
        val device = FakeDevice()
        val tool = ClickTool(device)
        val params = JsonObject().apply { addProperty("x", 100); addProperty("y", 100) }

        val result = gson.fromJson(tool.execute(params), JsonObject::class.java)

        assertTrue(result.get("success").asBoolean)
        assertTrue(result.get("snapped").asBoolean)
        assertEquals(listOf(200 to 230), device.clicks)
        assertEquals(200, result.get("screen_x").asInt)
        assertEquals(230, result.get("screen_y").asInt)
        assertEquals("确定", result.obj("hit_node").get("text").asString)
        assertEquals("设置", result.obj("page").get("title").asString)
        assertEquals("com.android.settings.Settings", result.obj("page").get("activity").asString)
        // 点击前画面被缓存，落点是实际点击位置
        assertEquals(200, device.cached?.landingX)
        assertEquals(230, device.cached?.landingY)
    }

    @Test
    fun coordinateClick_withoutControlTree_usesRawCoordinate() = runBlocking {
        val device = FakeDevice().apply { hit = null }
        val tool = ClickTool(device)
        val params = JsonObject().apply { addProperty("x", 100); addProperty("y", 200) }

        val result = gson.fromJson(tool.execute(params), JsonObject::class.java)

        assertFalse(result.get("snapped").asBoolean)
        assertFalse(result.has("hit_node"))
        assertEquals(listOf(150 to 300), device.clicks)
    }

    @Test
    fun indexClick_usesResolvedNodeCenter() = runBlocking {
        val device = FakeDevice().apply {
            indexHit = PointerHit("登录", PointerBounds(400, 800, 600, 900))
        }
        val tool = ClickTool(device)
        val params = JsonObject().apply { addProperty("index", 2) }

        val result = gson.fromJson(tool.execute(params), JsonObject::class.java)

        assertEquals("index", result.get("clicked_by").asString)
        assertEquals(listOf(500 to 850), device.clicks)
    }

    @Test
    fun indexError_isReturnedWithoutClicking() = runBlocking {
        val device = FakeDevice().apply { indexError = "Error: 编号失效" }
        val tool = ClickTool(device)

        val result = tool.execute(JsonObject().apply { addProperty("index", 1) })

        assertEquals("Error: 编号失效", result)
        assertTrue(device.clicks.isEmpty())
    }

    @Test
    fun preClick_withCoordinate_returnsMarkedFrameAndHit() = runBlocking {
        val device = FakeDevice()
        val store = InMemoryImageStore()
        val tool = PreClickTool(device, store)

        val result = gson.fromJson(
            tool.execute(JsonObject().apply { addProperty("x", 100); addProperty("y", 100) }),
            JsonObject::class.java
        )

        assertEquals("locate", result.get("mode").asString)
        assertEquals(1, result.get("image_number").asInt)
        assertTrue(result.get("would_snap").asBoolean)
        assertEquals("确定", result.obj("hit_node").get("text").asString)
        assertEquals(listOf(100, 200, 300, 260), result.obj("hit_node").getAsJsonArray("bounds").map { it.asInt })
        assertNotNull(store.getImage(1))
        assertTrue(device.clicks.isEmpty(), "pre_click 不能执行点击")
    }

    @Test
    fun preClick_withoutCoordinate_replaysLastClickFrame() = runBlocking {
        val device = FakeDevice()
        val store = InMemoryImageStore()
        val clickTool = ClickTool(device)
        val preClick = PreClickTool(device, store)
        clickTool.execute(JsonObject().apply { addProperty("x", 100); addProperty("y", 100) })

        val replay = gson.fromJson(preClick.execute(JsonObject()), JsonObject::class.java)

        assertEquals("replay", replay.get("mode").asString)
        assertEquals(200, replay.get("landing_x").asInt)
        assertEquals(230, replay.get("landing_y").asInt)
        assertEquals("确定", replay.obj("hit_node").get("text").asString)
    }

    @Test
    fun preClick_withoutCache_reportsNoReplay() = runBlocking {
        val tool = PreClickTool(FakeDevice(), InMemoryImageStore())

        val result = tool.execute(JsonObject())

        assertTrue(result.contains("没有上一次点击的画面可回放"))
    }

    @Test
    fun preClick_withoutVision_isRejected() = runBlocking {
        val device = FakeDevice().apply { vision = false }
        val tool = PreClickTool(device, InMemoryImageStore())

        val result = tool.execute(JsonObject().apply { addProperty("x", 1); addProperty("y", 2) })

        assertTrue(result.contains("不支持视觉"))
        assertTrue(device.clicks.isEmpty())
    }

    @Test
    fun clickBlockedWhenDeviceNotReady() = runBlocking {
        val device = FakeDevice().apply { ready = "Error: 无障碍未开启" }
        val tool = ClickTool(device)

        val result = tool.execute(JsonObject().apply { addProperty("x", 1); addProperty("y", 2) })

        assertEquals("Error: 无障碍未开启", result)
        assertTrue(device.clicks.isEmpty())
    }

    @Test
    fun clickTool_hasNoPixelDiffOrAutoReturnFields() {
        val device = FakeDevice()
        val tool = ClickTool(device)
        assertFalse(tool.description.contains("像素差"))
        assertFalse(tool.description.contains("自动返回"))
        assertEquals(null, tool.parameters.paramString("expect"))
        assertEquals(null, tool.parameters.paramInt("repeat"))
    }
}
