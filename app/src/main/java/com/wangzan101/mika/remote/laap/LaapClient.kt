package com.wangzan101.mika.remote.laap

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 连电脑上 LAAP 的 MCP 客户端（Laaper 新增）。
 *
 * ## 为什么需要它
 *
 * 上游 Mika 只有「电脑连手机」（relay + RemoteTaskHub），手机从来没有主动连出去过。
 * 而 LAAP 在电脑上跑着 369 个工具和整库记忆——手机看不见它们，就是半身不遂：
 * 存在电脑里的记忆调不出来，电脑能干的活手机上干不了。
 *
 * ## 为什么手写 SSE 而不引 okhttp-sse
 *
 * MCP 的 HTTP+SSE 传输只有两种事件（`endpoint` 和 `message`），解析规则不到 40 行。
 * 引一个库要多一份 4.x 的版本绑定，而我们只是想读两行 `data:`。自己写反而更可控：
 * 重连策略、超时、关闭时机全在手里，出问题看得见。
 *
 * ## 协议要点
 *
 * 1. `GET /sse` → 服务器先发 `event: endpoint` + `data: /messages?sessionId=xxx`
 * 2. 之后所有请求 `POST` 到那个 endpoint
 * 3. 响应**不**在 POST 的 body 里，而是从 SSE 流回来（按 JSON-RPC 的 id 对应）
 *
 * 第 3 条是这套传输最容易踩的地方：如果按普通 HTTP 的思路去看 POST 的返回值，
 * 会永远拿到 202 Accepted 而没有内容。
 */
class LaapClient(
    private val baseUrl: String,
    private val token: String? = null,
    private val client: OkHttpClient = defaultClient(),
) {

    sealed interface State {
        data object Disconnected : State
        data object Connecting : State
        data class Connected(val tools: Int) : State
        data class Failed(val reason: String) : State
    }

    @Serializable
    data class McpTool(
        val name: String,
        val description: String = "",
        @SerialName("inputSchema") val inputSchema: JsonObject? = null,
    )

    private val _state = MutableStateFlow<State>(State.Disconnected)
    val state: StateFlow<State> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nextId = AtomicLong(1)

    private var sseJob: Job? = null
    private var sseCall: okhttp3.Call? = null
    private var endpoint: String? = null
    private val pending = HashMap<Long, CompletableDeferred<JsonObject>>()

    private var toolsCache: List<McpTool> = emptyList()

    /** 上次刷新到的工具数（界面显示用）。 */
    val toolCount: Int get() = toolsCache.size

    /** 握手时已缓存的全量工具。界面直接用这个，不要再发一次 tools/list ——
     *  第二次请求会覆盖掉第一次拿到的结果（实测：先成功 14 个，再请求失败变 0 个）。 */
    val cachedTools: List<McpTool> get() = toolsCache

    /**
     * 建立连接并完成 MCP 握手。
     *
     * 返回前会真的拿到 tools/list 结果——**"连上了"应该是"能用了"的意思**，
     * 而不是"TCP 通了"。连不上或握手失败会返回错误，不会假装成功。
     */
    suspend fun connect(): Result<Int> = withContext(Dispatchers.IO) {
        close()
        _state.value = State.Connecting

        val ok = openSse()
        if (!ok) return@withContext Result.failure(IOException("无法建立 SSE 连接"))
        val ep = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
            while (endpoint == null) kotlinx.coroutines.delay(50)
            endpoint
        }
        if (ep == null) {
            close()
            _state.value = State.Failed("服务器没有返回 endpoint")
            return@withContext Result.failure(IOException("握手超时：服务器没有返回 endpoint"))
        }

        val init = callRpc(
            "initialize",
            buildJsonObject {
                put("protocolVersion", "2024-11-05")
                put("capabilities", buildJsonObject { })
                put("clientInfo", buildJsonObject {
                    put("name", "laaper")
                    put("version", "0.1")
                })
            },
        )
        if (init == null) {
            close()
            _state.value = State.Failed("initialize 失败")
            return@withContext Result.failure(IOException("initialize 没有返回"))
        }

        // 握手后按协议发一条 notifications/initialized（不需要响应）
        sendNotification("notifications/initialized", buildJsonObject { })

        val tools = fetchTools()
        toolsCache = tools
        _state.value = State.Connected(tools.size)
        Result.success(tools.size)
    }

    /** 拉工具列表。失败返回空列表，不抛——界面只是显示不出可选工具，不该因此崩。 */
    suspend fun fetchTools(): List<McpTool> {
        val r = callRpc("tools/list", buildJsonObject { })
        android.util.Log.i("LaapClient", "tools/list 原始响应: ${r?.toString()?.take(400)}")
        if (r == null) {
            android.util.Log.w("LaapClient", "tools/list 返回 null（endpoint=${endpoint}）")
            return emptyList()
        }
        val parsed = runCatching {
            r["result"]?.jsonObject?.get("tools")?.jsonArray
                ?.mapNotNull { el ->
                    val o = el.jsonObject
                    val name = o["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    McpTool(
                        name = name,
                        description = o["description"]?.jsonPrimitive?.content.orEmpty(),
                        inputSchema = o["inputSchema"]?.jsonObject,
                    )
                }.orEmpty()
        }
        android.util.Log.i("LaapClient", "tools 解析结果: ${parsed.getOrNull()?.size} 个, 异常=${parsed.exceptionOrNull()}")
        return parsed.getOrDefault(emptyList())
    }

    /**
     * 调一个工具。
     *
     * 返回 JSON-RPC 的 `result` 对象；失败返回 null。**不抛异常**：
     * 调用点通常在界面协程里，抛出去就是崩溃。
     */
    suspend fun callTool(name: String, args: JsonObject = buildJsonObject { }): JsonObject? {
        val r = callRpc(
            "tools/call",
            buildJsonObject {
                put("name", name)
                put("arguments", args)
            },
        ) ?: return null
        return r["result"]?.jsonObject
    }

    /**
     * 便捷：从工具结果里取出纯文本。
     *
     * MCP 的 tools/call 结果形状是 `{content:[{type:"text",text:"..."}]}`，
     * 每个调用点都写一遍解析太啰嗦，统一在这里做。
     */
    fun textOf(result: JsonObject?): String {
        if (result == null) return ""
        return runCatching {
            result["content"]?.jsonArray?.joinToString("\n") { el ->
                el.jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
            }.orEmpty()
        }.getOrDefault("")
    }

    fun close() {
        sseJob?.cancel()
        sseJob = null
        runCatching { sseCall?.cancel() }
        sseCall = null
        synchronized(pending) {
            pending.values.forEach { it.cancel() }
            pending.clear()
        }
        endpoint = null
        _state.value = State.Disconnected
    }

    // ------------------------------------------------------------ 内部

    private fun openSse(): Boolean {
        val builder = Request.Builder()
            .url(joinUrl(baseUrl, "/sse"))
            .header("Accept", "text/event-stream")
            .get()
        token?.takeIf { it.isNotBlank() }?.let { builder.header("Authorization", "Bearer $it") }

        val call = client.newCall(builder.build())
        sseCall = call
        val response = runCatching { call.execute() }.getOrElse { e ->
            _state.value = State.Failed(e.message ?: "连接失败")
            return false
        }
        if (!response.isSuccessful) {
            _state.value = State.Failed("HTTP ${response.code}")
            response.close()
            return false
        }

        sseJob = scope.launch {
            try {
                response.use { resp ->
                    val source = resp.body?.source() ?: return@use
                    var event = ""
                    val data = StringBuilder()
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.isEmpty() -> {
                                if (event.isNotEmpty() || data.isNotEmpty()) {
                                    onEvent(event.ifEmpty { "message" }, data.toString())
                                }
                                event = ""
                                data.clear()
                            }
                            line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                            line.startsWith("data:") -> {
                                if (data.isNotEmpty()) data.append('\n')
                                data.append(line.removePrefix("data:").trim())
                            }
                            line.startsWith(":") -> Unit   // 注释/心跳
                        }
                    }
                }
            } catch (_: Throwable) {
                // 主动 close 时也会走到这里，不当错误
            } finally {
                if (_state.value is State.Connected) _state.value = State.Disconnected
            }
        }
        return true
    }

    private fun onEvent(event: String, data: String) {
        when (event) {
            "endpoint" -> {
                endpoint = if (data.startsWith("http")) data else joinUrl(baseUrl, data)
            }
            "message" -> {
                val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
                val id = obj["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return
                synchronized(pending) { pending.remove(id) }?.complete(obj)
            }
        }
    }

    private suspend fun callRpc(method: String, params: JsonObject): JsonObject? {
        val ep = endpoint ?: return null
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        synchronized(pending) { pending[id] = deferred }

        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }.toString()

        val builder = Request.Builder()
            .url(ep)
            .post(body.toRequestBody(JSON))
            .header("Content-Type", "application/json")
        token?.takeIf { it.isNotBlank() }?.let { builder.header("Authorization", "Bearer $it") }

        // ★ 必须切到 IO 线程。OkHttp 的 execute() 是阻塞调用；callTool 是从界面协程（主线程）
        // 直接 await 的，不切线程就在 Android 上抛 NetworkOnMainThreadException ——
        // 之前日志里那句“POST tools/call 失败”的真因就是这个（connect 包了 withContext(IO)，
        // callTool 没有，所以握手/工具列表都正常，只有真正调工具时全挂）。
        val posted = withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val bodyText = runCatching { resp.body?.string()?.take(200) }.getOrNull()
                        android.util.Log.w("LaapClient", "POST $method → HTTP ${resp.code} ${bodyText ?: ""}")
                    }
                    resp.isSuccessful || resp.code in 200..299
                }
            }.onFailure { e ->
                // 只打“POST 失败”看不出是网络异常还是服务端拒了——这两件事方向完全不同。
                android.util.Log.w("LaapClient", "POST $method 异常: ${e.javaClass.simpleName}: ${e.message}")
            }.getOrDefault(false)
        }

        if (!posted) {
            android.util.Log.w("LaapClient", "POST $method 失败: $ep")
            synchronized(pending) { pending.remove(id) }
            return null
        }

        val result = withTimeoutOrNull(CALL_TIMEOUT_MS) { deferred.await() }
        if (result == null) {
            android.util.Log.w("LaapClient", "$method 超时（id=$id, ${CALL_TIMEOUT_MS}ms）")
            synchronized(pending) { pending.remove(id) }
        } else {
            android.util.Log.i("LaapClient", "$method 收到响应 id=$id")
        }
        return result
    }

    /** 通知类消息（无 id、无响应）。 */
    private fun sendNotification(method: String, params: JsonObject) {
        val ep = endpoint ?: return
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        }.toString()
        val builder = Request.Builder()
            .url(ep)
            .post(body.toRequestBody(JSON))
            .header("Content-Type", "application/json")
        token?.takeIf { it.isNotBlank() }?.let { builder.header("Authorization", "Bearer $it") }
        scope.launch { runCatching { client.newCall(builder.build()).execute().close() } }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private const val HANDSHAKE_TIMEOUT_MS = 8_000L
        private const val CALL_TIMEOUT_MS = 45_000L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)   // SSE 长连接不能有读超时
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        fun joinUrl(base: String, path: String): String {
            val b = base.trimEnd('/')
            val p = if (path.startsWith("/")) path else "/$path"
            return b + p
        }
    }
}
