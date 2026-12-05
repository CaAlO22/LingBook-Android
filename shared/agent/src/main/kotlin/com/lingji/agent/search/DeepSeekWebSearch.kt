package com.lingji.agent.search

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** 搜索开启后本次请求实际走哪条路径。 */
enum class WebSearchMode {
    /** 开关关闭，或没有可用 DeepSeek Key。 */
    OFF,

    /** 路径一：当前模型自带联网能力，把 `deepseek_web_search` 声明进请求 tools 让服务端搜索。 */
    DEEPSEEK_NATIVE,

    /** 路径二：由灵记自己调用 DeepSeek Search 接口，把结果作为工具返回值喂给当前模型。 */
    DEEPSEEK_PROXY
}

/**
 * 两条搜索路径的判定与请求体整形（单一真源，安卓与桌面共用）。
 *
 * 依据官方文档「联网工具」小节
 * （https://api-docs.deepseek.com/zh-cn/guides/web_tools/）：
 * Chat Completions 里以 `"tools": [{"type": "deepseek_web_search"}]` 声明，
 * 搜索与抓取都在服务端完成，客户端不执行任何工具。
 *
 * ### 与自定义 function tools 可以共存（已实测，成本优先）
 * 文档「错误」小节那条 400 原文是
 * `tools: other tools cannot be used together with deepseek_web_search, deepseek_read_url, safety_check or title yet`，
 * 「原因」列写的是「声明了其他**服务端**工具」，并不包含 `type: "function"`。2026-12-05 用真实 Key 实测确认：
 * - `deepseek-flash` + `deepseek_web_search` + 40 个 function tools → HTTP 200；
 *   模型照常发起 function call，服务端搜索也照常触发
 *   （`usage.server_tool_use.tool_search` 非 0，回答带 `annotations` 引用）。
 * - 原生搜索本身不计费（价格页：自 2026-11-18 起服务端搜索/抓取不再计费），只有 token 计费。
 *   同一思考档位下原生只是省下按次搜索费、不会更贵（代理路径除 token 外还另收 ¥5/1000 次），
 *   因此**能走原生就绝不退到收费的 Search 接口**（见 [allowMixingWithFunctionTools]）。
 *
 * 真正会 400 的是另外两件事（同样实测）：声明原生工具后再传非 text 的 `response_format`
 * （`response_format: only 'text' is supported together with …`），以及思考模式下强制
 * `tool_choice`（`Thinking mode does not support this tool_choice`）。安卓与桌面两套
 * `DeepSeekRequestStrategy` 都不发这两个字段，所以混用没有额外风险；将来若要发，
 * 必须在那类请求里不声明原生工具。
 */
object DeepSeekWebSearch {

    /** 供应商 id，与 `ProviderConfig.id` / `APIProvider.DEEPSEEK.name` 对齐。 */
    const val PROVIDER_ID = "DEEPSEEK"

    /** 文档中的联网工具名；Chat Completions 下 `tools[].type` 直接用它。 */
    const val NATIVE_TOOL_TYPE = "deepseek_web_search"

    /** 路径二注册给模型的工具名。 */
    const val PROXY_TOOL_NAME = "web_search"

    /**
     * 是否与自定义 function tools 混用同一个 `tools` 数组。**必须保持 true**。
     *
     * 实测（真实 Key，2026-12-05）：`deepseek-flash` 同时声明原生联网工具与 40 个
     * function tools 返回 HTTP 200，function calling 与服务端搜索都正常工作。
     * 置为 false 会让灵记的每一个 agent 轮次（每轮都带 schemas() 的全部工具）
     * 从「搜索不计费」退化成「每次有结果收 ¥0.005」，纯属白花余额——见类注释的成本说明。
     */
    const val allowMixingWithFunctionTools = true

    /**
     * 走路径一（原生联网工具）的模型名判定：别名归一，不做精确匹配。
     *
     * 官方文档「联网工具」只点名「请使用 `deepseek-flash` 模型」；价格页脚注又说明旧模型名
     * （`deepseek-v4-flash`、`deepseek-v4-flash-vision-exp`）仍可调用、由 V4.1-Flash 承接并按 Flash 计费。
     * 实测这些旧名、以及 `deepseek-chat` / `deepseek-reasoner`，带原生声明都返回 200，
     * 响应里的 `model` 归一为 `deepseek-flash`。判定写窄了不会报错，只会把本可免费的搜索
     * 推去走收费接口，所以这里按「flash 家族 + 已知旧名」放宽。
     *
     * 反过来 [NATIVE_UNSUPPORTED_MODELS] 必须显式排除：实测 `deepseek-v4-pro` 带原生声明直接 400
     * （`The server-side tool calls (deepseek_web_search, deepseek_read_url) and the title generation
     * feature are unavailable for model deepseek-v4-pro. Please use deepseek-flash instead.`）。
     */
    val NATIVE_WEB_SEARCH_MODELS: Set<String> = setOf("deepseek-flash")

    /** 已被路由到 Flash 的旧模型名；留着这些名字的模型配置同样该走免费的原生搜索。 */
    val NATIVE_WEB_SEARCH_LEGACY_MODELS: Set<String> = setOf("deepseek-chat", "deepseek-reasoner")

    /** 明确不支持服务端联网工具的模型，优先级高于放宽匹配。 */
    val NATIVE_UNSUPPORTED_MODELS: Set<String> = setOf("deepseek-v4-pro")

    /** 模型名（去空格、转小写）能否声明 `deepseek_web_search`。 */
    fun supportsNativeWebSearch(modelName: String?): Boolean {
        val model = modelName?.trim()?.lowercase().orEmpty()
        if (model.isEmpty()) return false
        if (model in NATIVE_UNSUPPORTED_MODELS) return false
        return model in NATIVE_WEB_SEARCH_MODELS ||
            model in NATIVE_WEB_SEARCH_LEGACY_MODELS ||
            model.contains("flash")
    }

    /** 本次开关生效后的目标路径：DeepSeek 供应商且模型支持原生联网工具才走路径一。 */
    fun resolveMode(providerId: String?, modelName: String?, enabled: Boolean): WebSearchMode {
        if (!enabled) return WebSearchMode.OFF
        val provider = providerId?.trim()?.uppercase().orEmpty()
        if (provider != PROVIDER_ID) return WebSearchMode.DEEPSEEK_PROXY
        return if (supportsNativeWebSearch(modelName)) {
            WebSearchMode.DEEPSEEK_NATIVE
        } else {
            WebSearchMode.DEEPSEEK_PROXY
        }
    }

    /**
     * 结合本轮已带的 function tools 数量，收敛成本轮真正可用的路径。
     *
     * 原生联网工具与 function tools 可以共存（见类注释的实测依据），所以带工具**不再降级**。
     * 保留这个入口只为了 [allowMixingWithFunctionTools] 被改回 false 时仍能一处生效：
     * 那时一旦上游已经有工具，就把 [WebSearchMode.DEEPSEEK_NATIVE] 收敛为
     * [WebSearchMode.DEEPSEEK_PROXY]，让搜索仍然可用而不是整轮失败。
     */
    fun effectiveMode(declared: WebSearchMode, functionToolCount: Int): WebSearchMode = when {
        declared == WebSearchMode.DEEPSEEK_NATIVE &&
            functionToolCount > 0 &&
            !allowMixingWithFunctionTools -> WebSearchMode.DEEPSEEK_PROXY

        else -> declared
    }

    /** `{"type": "deepseek_web_search"}` —— Chat Completions 的声明形式。 */
    fun nativeToolDeclaration(): JsonObject = JsonObject().apply {
        addProperty("type", NATIVE_TOOL_TYPE)
    }

    /**
     * 解析本次搜索该用哪个 DeepSeek Key。
     *
     * 优先用搜索设置里定下来的 Key（复用模型配置或用户单独填写）；
     * 为空时退回当前请求自带的主模型 Key —— 主模型本身就是 DeepSeek 时这样最省事。
     */
    fun resolveSearchApiKey(webSearchApiKey: String?, primaryApiKey: String?): String {
        val dedicated = webSearchApiKey?.trim().orEmpty()
        if (WebSearchGate.isWellFormed(dedicated)) return dedicated
        return primaryApiKey?.trim().orEmpty()
    }

    /**
     * 请求构造的统一入口：算出本轮路径，并按路径整形 `tools`。
     *
     * 两端 `DeepSeekRequestStrategy` 都只调这一个函数，保证安卓与桌面的请求体一致。
     * 开关开着但拿不到可用 Key 时按关闭处理，避免发出必然失败的请求。
     */
    fun resolveRequestTools(
        providerId: String?,
        modelName: String?,
        enabled: Boolean,
        webSearchApiKey: String?,
        primaryApiKey: String?,
        tools: JsonArray?
    ): Pair<WebSearchMode, JsonArray?> {
        val searchApiKey = resolveSearchApiKey(webSearchApiKey, primaryApiKey)
        // 开关开着但没有可用 Key 时按关闭处理，避免发出必然失败的请求。
        val declared = if (WebSearchGate.isWellFormed(searchApiKey)) {
            resolveMode(providerId, modelName, enabled)
        } else {
            WebSearchMode.OFF
        }
        val mode = effectiveMode(declared, tools?.size() ?: 0)
        return mode to applyTo(tools, mode)
    }

    /**
     * 本轮实际使用的搜索路径；UI 与工具注册用它展示/决定是否暴露 `web_search`。
     */
    fun resolveModeForRun(
        providerId: String?,
        modelName: String?,
        enabled: Boolean,
        webSearchApiKey: String?,
        primaryApiKey: String?
    ): WebSearchMode {
        val searchApiKey = resolveSearchApiKey(webSearchApiKey, primaryApiKey)
        if (!WebSearchGate.isWellFormed(searchApiKey)) return WebSearchMode.OFF
        return resolveMode(providerId, modelName, enabled)
    }

    /**
     * 按本轮路径整形请求的 `tools` 数组。
     *
     * - [WebSearchMode.DEEPSEEK_NATIVE]：先去掉重复的联网工具声明（文档规定
     *   「`deepseek_web_search` can only be declared once」）与收费的 [PROXY_TOOL_NAME]
     *   function 工具，再追加原生声明。剔除收费工具是成本要求：原生搜索不按次计费，
     *   而 `web_search` 是个带参数说明的显式工具，模型两者优先级更高的是它——
     *   同时挂着就等于在本可免按次费的轮次上，多付 ¥5/1000 次搜索费、再多花一次工具往返的 token。
     *   注意这里改的是真正发给模型的数组（两端 `DeepSeekRequestStrategy` 都走这个函数），
     *   工具本身仍然注册着，代理轮次与在途轮次照常可执行。
     * - [WebSearchMode.DEEPSEEK_PROXY] / [WebSearchMode.OFF]：保留 `web_search`，
     *   只剔除残留的原生声明，避免关掉开关或换到不支持的模型后还在让服务端联网。
     */
    fun applyTo(tools: JsonArray?, mode: WebSearchMode): JsonArray? {
        val wantNative = mode == WebSearchMode.DEEPSEEK_NATIVE
        if (tools == null) {
            return if (wantNative) JsonArray().apply { add(nativeToolDeclaration()) } else null
        }
        val hasNative = containsNativeDeclaration(tools)
        val hasProxy = containsProxyTool(tools)
        // 已是目标形态就别重新序列化一遍。
        if (wantNative == hasNative && (!wantNative || !hasProxy)) return tools
        val out = JsonArray()
        tools.forEach { element ->
            if (isNativeDeclaration(element)) return@forEach
            // 原生轮次：收费的 web_search 不给模型看。
            if (wantNative && isProxyToolDeclaration(element)) return@forEach
            out.add(element)
        }
        if (wantNative) out.add(nativeToolDeclaration())
        return out
    }

    private fun containsNativeDeclaration(tools: JsonArray): Boolean =
        tools.any { isNativeDeclaration(it) }

    private fun containsProxyTool(tools: JsonArray): Boolean = tools.any { isProxyToolDeclaration(it) }

    /** 路径二那个收费工具的声明形式：`{"type":"function","function":{"name":"web_search"}}`。 */
    private fun isProxyToolDeclaration(element: com.google.gson.JsonElement?): Boolean {
        if (element == null || !element.isJsonObject) return false
        val obj = element.asJsonObject
        if (obj.get("type")?.takeIf { !it.isJsonNull }?.asString != "function") return false
        return obj.getAsJsonObject("function")
            ?.get("name")?.takeIf { !it.isJsonNull }?.asString == PROXY_TOOL_NAME
    }

    private fun isNativeDeclaration(element: com.google.gson.JsonElement?): Boolean {
        if (element == null || !element.isJsonObject) return false
        val type = element.asJsonObject.get("type")?.takeIf { !it.isJsonNull }?.asString ?: return false
        return type == NATIVE_TOOL_TYPE
    }

    /**
     * 请求被拒时判断是否属于文档里的「工具不能同时使用」冲突。
     *
     * 供上层在万一踩到时给出准确提示，而不是把 400 原样丢给用户。
     */
    fun isToolConflict(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val lower = message.lowercase()
        return lower.contains(NATIVE_TOOL_TYPE.lowercase()) &&
            (lower.contains("cannot be used together") || lower.contains("can only be declared once"))
    }

    /**
     * 路径二是否该把 `web_search` 工具暴露给模型。
     *
     * 供**知道本轮模型**的调用方使用（桌面注册工具时用）。安卓的 `ToolProvider.schemas()`
     * 是同步的、不带模型信息，所以那边的成本保障落在 [applyTo] 上：请求体构造时按本轮
     * 路径把收费工具从数组里剔掉。
     */
    fun shouldExposeProxyTool(mode: WebSearchMode): Boolean = mode == WebSearchMode.DEEPSEEK_PROXY

    /** 供设置页展示的一句话说明。 */
    fun describeMode(mode: WebSearchMode): String = when (mode) {
        WebSearchMode.OFF -> "搜索未开启"
        WebSearchMode.DEEPSEEK_NATIVE ->
            "由 DeepSeek 服务端联网搜索与读页：搜索不按次计费，结果只按 token 计入本轮用量"
        WebSearchMode.DEEPSEEK_PROXY ->
            "当前模型不支持 DeepSeek 服务端搜索，由灵记调用 DeepSeek 搜索接口：除 token 外另按次扣费（1000 次有结果 ¥5）"
    }
}
