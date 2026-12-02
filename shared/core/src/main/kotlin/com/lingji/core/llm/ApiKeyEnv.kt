package com.lingji.core.llm

/**
 * API Key 的环境变量引用解析。
 *
 * 支持两种写法：
 * - `env:NAME`
 * - `${NAME}`
 *
 * 其它值（包括空串、`sk-...` 等）一律按字面 Key 处理，保持旧设置兼容。
 * 变量名查找遵循 Windows 环境变量语义：不区分大小写（`env:Path` 等价于 `PATH`）。
 *
 * 只在每次发请求 / PING 时调用 [resolve]，保存设置时永远存原始引用字符串；
 * 因此修改环境变量后重启应用即可生效，不需要重新填写 Key。
 */
object ApiKeyEnv {

    private val ENV_PREFIX = Regex("^env:(.*)$", RegexOption.IGNORE_CASE)
    private val BRACED = Regex("^\\$\\{(.*)}$")

    /** 解析出的引用：[name] 为变量名，[form] 为原始写法（打码/报错时展示）。 */
    data class Reference(val name: String, val form: String)

    class ResolveException(
        val variableName: String,
        val reason: String,
        val reference: String,
    ) : Exception(
        "API Key 环境变量「$variableName」$reason（当前填写：$reference）。请设置该环境变量后重启应用。"
    )

    /** 识别引用写法；不是引用返回 null。 */
    fun parse(raw: String): Reference? {
        val text = raw.trim()
        ENV_PREFIX.matchEntire(text)?.let { return Reference(it.groupValues[1].trim(), text) }
        BRACED.matchEntire(text)?.let { return Reference(it.groupValues[1].trim(), text) }
        return null
    }

    fun isReference(raw: String): Boolean = parse(raw) != null

    /**
     * 解析出实际 Key。
     * @param lookup 环境变量查找函数，默认读取进程环境（测试可注入）。
     * @throws ResolveException 变量不存在、为空或引用缺变量名。
     */
    fun resolve(raw: String, lookup: (String) -> String? = ::systemLookup): String {
        val reference = parse(raw) ?: return raw
        if (reference.name.isEmpty()) {
            throw ResolveException("-", "引用格式不正确：缺少变量名", reference.form)
        }
        val value = lookup(reference.name)
            ?: throw ResolveException(reference.name, "不存在", reference.form)
        if (value.isBlank()) {
            throw ResolveException(reference.name, "为空", reference.form)
        }
        return value
    }

    /** 日志/界面展示用打码：引用原样展示变量名，字面 Key 一律 `***`。 */
    fun mask(raw: String): String {
        val reference = parse(raw)
        return when {
            reference != null -> reference.form
            raw.isBlank() -> "（空）"
            else -> "***"
        }
    }

    /** 进程环境查找；Windows 下先按原样查，再显式忽略大小写兜底。 */
    fun systemLookup(name: String): String? {
        System.getenv(name)?.let { return it }
        return System.getenv().entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
    }
}
