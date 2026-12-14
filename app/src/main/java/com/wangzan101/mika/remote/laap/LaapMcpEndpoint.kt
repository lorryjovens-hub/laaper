package com.wangzan101.mika.remote.laap

import com.wangzan101.mika.core.cap.mcp.McpEndpoint
import com.wangzan101.mika.core.cap.mcp.McpResult
import com.wangzan101.mika.core.cap.mcp.McpToolDescriptor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 把电脑上的 LAAP Hub（8091 的 MCP 服务）接成 Mika 核心认识的一个 MCP 端点。
 *
 * ## 这条线补的是什么
 *
 * 上游 Mika 只有「电脑 → 手机」（手机当服务器，电脑派任务进来）。手机自己从来
 * 没有把电脑的工具挂给聊天里的模型——所以「帮我看看电脑上那台机器 D 盘还剩多少」
 * 这种话，手机只能回一句「我做不到」。
 *
 * 挂上之后，聊天里的模型就看得见电脑的 18 个常驻工具：
 * 「电脑操作」走 laap_tool_search / laap_tool_call（能查到全部 355 个引擎工具），
 * 「电脑 CLI」走 laap_remote_run（被控机主动领活执行命令，不需要公网 IP），
 * 记忆走 laap_recall / laap_remember。
 *
 * ## 为什么不是把 355 个工具全塞给模型
 *
 * 355 个工具的 schema 是八万多 token，手机端的上下文撑不住，模型也会「看花眼」。
 * 电脑上的 relay 自己已经做了分层（lean 档只常驻 18 个，其余用 laap_tool_search 找），
 * 这里**不重新发明分层**——relay 给什么就挂什么。
 */
class LaapMcpEndpoint(
    private val client: LaapClient,
    tools: List<LaapClient.McpTool>,
) : McpEndpoint {

    override val serverId: String = "laap"

    private val descriptors: List<McpToolDescriptor> = tools.map { t ->
        McpToolDescriptor(
            name = t.name,
            description = t.description,
            // MCP 规范里 inputSchema 必有，缺了也给一个空对象 schema——
            // 不然 ToolDef 取 properties / required 时会拿到 null 直接崩。
            inputSchema = t.inputSchema ?: buildJsonObject { put("type", "object") },
        )
    }

    override fun tools(): List<McpToolDescriptor> = descriptors

    override suspend fun call(name: String, arguments: JsonObject): McpResult {
        val r = client.callTool(name, arguments)
        // 回不来（连接断了/超时）：说人话。把「电脑没回话」跟「电脑说做不了」分开，
        // 不然模型会照着「做不了」去编一个理由。
        if (r == null) return McpResult("电脑没有回话（连接断了，或超过 45 秒没回）", isError = true)
        val isError = (r["isError"] as? JsonPrimitive)?.booleanOrNull ?: false
        val text = client.textOf(r).ifBlank { r.toString() }
        return McpResult(text, isError)
    }
}

/**
 * 手机聊天接电脑那条线的持有者（进程内单例）。
 *
 * 连接本身很贵（SSE 长连接 + initialize + tools/list 三趟），不能每个任务都重新握手，
 * 所以连上就留着；断了（state 不再是 Connected）下次再重连。
 * 配置没开或没填就当没有这条线——**不偷偷往局域网发请求**。
 */
object LaapBridge {
    private val lock = Mutex()

    @Volatile
    private var client: LaapClient? = null

    suspend fun endpoint(cfg: LaapSettings.Config): LaapMcpEndpoint? = lock.withLock {
        if (!cfg.configured || !cfg.enabled) return null
        val old = client
        if (old != null && old.state.value is LaapClient.State.Connected) {
            return LaapMcpEndpoint(old, old.cachedTools)
        }
        old?.close()
        val fresh = LaapClient(cfg.url, cfg.token)
        val result = fresh.connect()
        if (result.isFailure) {
            fresh.close()
            return null
        }
        client = fresh
        LaapMcpEndpoint(fresh, fresh.cachedTools)
    }

    fun close() {
        client?.close()
        client = null
    }
}
