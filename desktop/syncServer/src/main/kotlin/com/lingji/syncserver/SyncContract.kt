package com.lingji.syncserver

/**
 * Python 参考服务端 `server/lingji_sync_server.py` 的协议常量与模型目录种子。
 * 这份文件是「唯一合约来源」的 Kotlin 镜像：表白名单、字段名、分片参数、默认目录都必须一致。
 */
object SyncContract {

    /** 允许同步的表：表名 -> (主键字段, 更新时间字段)。 */
    val TABLES: Map<String, TableConf> = linkedMapOf(
        "subjects" to TableConf("id", "updatedAt"),
        "fragments" to TableConf("id", "updatedAt"),
        "notebook_pages" to TableConf("id", "updatedAt"),
        "folders" to TableConf("id", "updatedAt"),
        "home_conversations" to TableConf("id", "updated_at"),
        "home_messages" to TableConf("id", "updatedAt"),
        "agent_memories" to TableConf("id", "updatedAt"),
        "habits" to TableConf("key", "updatedAt"),
        "impressions" to TableConf("id", "updatedAt"),
        "profile_clues" to TableConf("id", "updatedAt"),
        "diary" to TableConf("id", "updatedAt"),
        "subject_summaries" to TableConf("subjectId", "updatedAt"),
        "todo_items" to TableConf("id", "updatedAt"),
        "model_configs" to TableConf("id", "updatedAt"),
        "app_settings" to TableConf("id", "updatedAt"),
        "agent_workflows" to TableConf("id", "updatedAt"),
        "workflow_nodes" to TableConf("id", "updatedAt"),
        "workflow_assets" to TableConf("id", "updatedAt"),
    )

    // v7：同步助理记忆、习惯、印象与档案线索，支持带代次的主动执行租约。
    const val SCHEMA_VERSION = 7

    const val MAX_BODY_BYTES = 64L * 1024 * 1024
    const val ASSET_CHUNK_SIZE = 4 * 1024 * 1024
    const val ASSET_STAGING_TTL_MS = 24L * 60 * 60 * 1000
    const val ASSET_MAX_SIZE = 4L * 1024 * 1024 * 1024

    val SHA256_RE = Regex("^[0-9a-f]{64}$")
    val SAFE_ASSET_PART = Regex("^[A-Za-z0-9._-]+$")

    data class TableConf(val idField: String, val updatedField: String)

    /** 资产 id 约定为 `<workflowId>/<fileName>`；非法时返回 null（防路径穿越）。 */
    fun splitAssetId(assetId: String?): Pair<String, String>? {
        if (assetId == null) return null
        val slash = assetId.indexOf('/')
        if (slash <= 0 || slash == assetId.lastIndex) return null
        val workflowId = assetId.substring(0, slash)
        val name = assetId.substring(slash + 1)
        if (workflowId == "." || workflowId == ".." || name == "." || name == "..") return null
        if (!SAFE_ASSET_PART.matches(workflowId) || !SAFE_ASSET_PART.matches(name)) return null
        return workflowId to name
    }
}

/** 模型目录种子（与 Python 版 DEFAULT_MODEL_CATALOG 完全一致）。 */
object DefaultModelCatalog {
    data class Seed(
        val id: String,
        val name: String,
        val description: String = "",
        val supportsVision: Boolean = false,
        /** null = 沿用供应商默认档位；空表 = 不支持思考。 */
        val thinkingLevels: List<String>? = null,
    )

    val PROVIDERS: Map<String, List<Seed>> = linkedMapOf(
        "OPENAI" to listOf(
            Seed("gpt-6-astra", "GPT-6 Astra", "最强旗舰，1.05M 上下文，复杂推理、编程、研究与文档创作", true),
            Seed("gpt-6.1-sol", "GPT-6.1 Sol", "接近 Astra 的智能，价格约为其五分之一，适合日常高价值工作", true),
            Seed("gpt-6.1-terra", "GPT-6.1 Terra", "快速高效，视觉推理与精细计算机操作，1.05M 上下文", true),
            Seed("gpt-6-luna", "GPT-6 Luna", "成本最低，适合高并发、大批量的日常任务", true),
        ),
        "DOUBAO" to listOf(
            Seed("doubao-seed-2-1-pro-260915", "Doubao Seed 2.1 Pro", "官方推荐旗舰，1M 上下文，Coding/Agent/多模态全面升级", true),
            Seed("doubao-seed-2-1-lite-260915", "Doubao Seed 2.1 Lite", "全模态理解，1M 上下文，性能与成本均衡", true),
            Seed("doubao-seed-evolving", "Doubao Seed Evolving", "周级迭代的 Coding & Agent 模型，1M 上下文，能力持续进化", false),
            Seed("doubao-seed-2-1-pro-260628", "Doubao Seed 2.1 Pro (0628)", "面向生产级任务，升级编程、智能体与多模态能力", true),
            Seed("doubao-seed-2-1-turbo-260628", "Doubao Seed 2.1 Turbo", "效果与成本均衡，适合高频调用", true),
        ),
        "XIAOMI" to listOf(
            Seed("mimo-v2.6-pro", "MiMo-V2.6-Pro", "最新旗舰推理模型，全模态，面向长程任务与高价值工作", true),
            Seed("mimo-v2.6-flash", "MiMo-V2.6-Flash", "全模态高效推理，高智能低成本，适合规模化调用", true),
            Seed("mimo-v2.6-pro-ultraspeed", "MiMo-V2.6-Pro-UltraSpeed", "V2.6-Pro 旗舰性能，最高 20 倍推理速度，面向强实时场景", true),
        ),
        "BAILIAN" to listOf(
            Seed("qwen4-max", "Qwen 4 Max", "最新旗舰，1M 上下文，推理、视觉与 Agent 能力全面升级", true, listOf("OFF", "LOW", "MEDIUM", "HIGH", "MAX")),
            Seed("qwen3.7-plus", "Qwen 3.7 Plus", "均衡之选，1M 上下文，文本、图像与视频理解，成本更优", true),
            Seed("qwen3.8-flash", "Qwen 3.8 Flash", "成本优先，1M 上下文，适合高频规模化调用", true),
            Seed("qwen3.8-max", "Qwen 3.8 Max", "上一代旗舰，1M 上下文，推理与视觉理解", true, listOf("OFF", "LOW", "MEDIUM", "MAX")),
            Seed("qwen-long", "Qwen Long", "1000 万上下文，适合长文档分析与总结", false, emptyList()),
        ),
        "ZHIPU" to listOf(
            Seed("glm-5.3", "GLM-5.3", "最新旗舰，编程与智能体能力最强，1M 上下文（始终开启思考）", false, listOf("LOW", "HIGH", "MAX")),
            Seed("glm-5.3-flash", "GLM-5.3-Flash", "原生多模态，可理解图片/视频/文件，成本极低", true, listOf("LOW", "HIGH", "MAX")),
            Seed("glm-5.3-flashx", "GLM-5.3-FlashX", "GLM-5.3-Flash 高速版，推理速度约 200 tokens/s", true, listOf("LOW", "HIGH", "MAX")),
            Seed("glm-5v-turbo", "GLM-5V-Turbo", "多模态 Coding 基座，视觉理解、推理与代码生成，200K 上下文", true, listOf("LOW", "HIGH", "MAX")),
            Seed("glm-5.2", "GLM-5.2", "复杂长程任务稳定执行，Coding 从代码生成走向工程交付", false, listOf("OFF", "LOW", "MEDIUM", "HIGH", "MAX")),
            Seed("glm-4.7", "GLM-4.7", "日常主力，性价比高，通用对话与推理", false),
            Seed("glm-4.7-flash", "GLM-4.7-Flash", "免费文本模型，快速响应，轻量任务", false),
            Seed("glm-4.6v", "GLM-4.6V", "视觉推理模型，支持 128K 上下文", true),
        ),
        "DEEPSEEK" to listOf(
            Seed("deepseek-flash", "DeepSeek-V4.1-Flash", "最新旗舰，1M 上下文，原生多模态，性能与成本全面超越 V4-Pro", true),
            Seed("deepseek-v4-pro", "DeepSeek-V4-Pro", "上一代旗舰，1M 上下文，通用对话、推理与 Agent 任务", false),
        ),
        "KIMI" to listOf(
            Seed("kimi-k3.1-pro", "Kimi K3.1 Pro", "最新旗舰，1M 上下文，原生视觉，推理与 Agent 能力再升级", true),
            Seed("kimi-k3.1-pro-highspeed", "Kimi K3.1 Pro Highspeed", "K3.1 Pro 高速版，约 2～3 倍速度，1M 上下文，原生视觉", true),
            Seed("kimi-k3", "Kimi K3", "上一代旗舰，1M 上下文，原生视觉，编程与 Agent 能力", true),
        ),
        "HUNYUAN" to listOf(
            Seed("hy4", "Hy4", "最新旗舰，1M 上下文，Agent 与长程任务能力最强，支持图片理解", true),
            Seed("hy4-flash", "Hy4 Flash", "轻量高效，1M 上下文，适合日常高频调用，支持图片理解", true),
            Seed("hy3", "Hy3", "上一代主力模型，256K 上下文，效果与成本均衡", false, listOf("OFF", "LOW", "HIGH")),
        ),
    )
}
