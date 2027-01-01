package com.wangzan101.mika.core.remote

import com.wangzan101.mika.core.device.DeviceAccess
import com.wangzan101.mika.core.device.DeviceAccessPort
import com.wangzan101.mika.core.device.DeviceAccessStore
import com.wangzan101.mika.core.device.DeviceCredential
import com.wangzan101.mika.core.device.DeviceState
import com.wangzan101.mika.core.device.CredentialKind
import com.wangzan101.mika.core.device.CredentialProbe
import com.wangzan101.mika.core.mcp.FakeRemoteTasks
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * 硬件桌宠通道的端到端契约（Laaper 新增）。
 *
 * 这里要证明的是一句具体的话：
 * **一台拿设备令牌的 ESP32，能派任务让手机干活，但永远碰不到屏幕控制。**
 *
 * 为什么值得单独写一个测试：这条边界不是靠"我们没写那个功能"保证的，
 * 而是靠 [RemoteHost] 认出设备令牌后切换到 `deviceAccess=false` 的那套接口。
 * 万一哪天有人把 resolver 接错、或者把两个 surface 合并了，
 * 这个测试会红——而不是等到某台桌宠把用户手机点乱了才发现。
 */
class HardwareDeviceChannelTest {

    private val mainToken = "main-owner-token-aaaaaaaaaaaaaaaaaaaa"
    private val deviceToken = "device-token-bbbbbbbbbbbbbbbbbbbbbbbb"

    private val deviceStore = object : DeviceAccessStore {
        override val enabled = true
        override val credentialConfigured = false
        override val attemptBlocked = false
        override fun credential(): DeviceCredential? = null
        override fun beginAttempt(credential: DeviceCredential) = false
        override fun completeAttempt(credential: DeviceCredential) = Unit
    }

    @Volatile private var writes = 0
    private val devicePort = object : DeviceAccessPort {
        override suspend fun state() = DeviceState(true, false, false, false, true, true)
        override suspend fun wake(): Boolean { writes++; return true }
        override suspend fun dismiss(): Boolean { writes++; return true }
        override suspend fun probeCredential(kind: CredentialKind): CredentialProbe? = CredentialProbe(false)
        override suspend fun enter(credential: DeviceCredential): Boolean { writes++; return true }
    }

    private fun host(tasks: FakeRemoteTasks) = RemoteHost(
        tasks = tasks,
        token = { mainToken },
        port = 0,
        allowAllInterfaces = false,
        serverVersion = "test",
        device = DeviceAccess(devicePort, deviceStore),
        // 只认这一个设备令牌；其他一律当"不是设备"
        deviceTokenResolver = { t -> if (t == deviceToken) "hw_test" else null },
    )

    private fun mcpReq(body: String, token: String) = HttpRequest(
        method = "POST",
        path = "/mcp",
        headers = mapOf(
            "authorization" to "Bearer $token",
            "content-type" to "application/json",
        ),
        body = body.toByteArray(Charsets.UTF_8),
        remote = InetAddress.getByName("192.168.1.50"),
        source = "192.168.1.50",
    )

    private fun toolNames(resp: HttpResponse): List<String> {
        val text = String(resp.body, Charsets.UTF_8)
        val root = Json.parseToJsonElement(text).jsonObject
        val tools = root["result"]?.jsonObject?.get("tools")?.jsonArray ?: return emptyList()
        return tools.map { it.jsonObject["name"]?.jsonPrimitive?.content.orEmpty() }
    }

    private fun toolsList(token: String, tasks: FakeRemoteTasks): List<String> {
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
        return toolNames(host(tasks).handle(mcpReq(body, token)))
    }

    @Test
    fun `设备令牌能连上，并且看得到派任务的工具`() {
        val tasks = FakeRemoteTasks()
        val names = toolsList(deviceToken, tasks)

        assertTrue("设备必须能派任务——这是桌宠存在的意义", names.contains("mika_run_task"))
        assertTrue("还要能等结果", names.contains("mika_wait_task"))
        assertTrue("能查状态", names.contains("mika_task_status"))
        assertTrue("能中途引导", names.contains("mika_steer_task"))
    }

    @Test
    fun `设备令牌看不到屏幕控制类工具`() {
        val tasks = FakeRemoteTasks()
        val deviceNames = toolsList(deviceToken, tasks)
        val ownerNames = toolsList(mainToken, tasks)

        // 主令牌能看到的设备类工具，一个都不能出现在设备通道里
        val deviceOnly = ownerNames - deviceNames.toSet()
        assertTrue(
            "主人的工具集应严格大于设备（否则降权没生效）。多出来的：$deviceOnly",
            deviceOnly.isNotEmpty(),
        )
        // 具体点：这些是能碰手机的手，设备不该有
        listOf("mika_device_state", "mika_wake_device", "mika_enter_credential").forEach { dangerous ->
            if (ownerNames.contains(dangerous)) {
                assertFalse("设备不该拿到 $dangerous", deviceNames.contains(dangerous))
            }
        }
    }

    @Test
    fun `设备真的能派一个任务进来，任务落到任务系统里`() {
        val tasks = FakeRemoteTasks()
        val body = """
            {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{
              "name":"mika_run_task",
              "arguments":{"goal":"帮我把今天的未读消息汇总一下"}
            }}
        """.trimIndent()

        val resp = host(tasks).handle(mcpReq(body, deviceToken))
        val text = String(resp.body, Charsets.UTF_8)

        assertEquals("应返回 200", 200, resp.status)
        assertFalse("不该是错误", text.contains("\"error\""))
        assertEquals("任务应真的进了任务系统", 1, tasks.tasks.size)
        assertTrue(
            "目标原样传进去了",
            tasks.tasks.values.first().goal.contains("未读消息"),
        )
    }

    @Test
    fun `没有令牌的设备连门口都进不去`() {
        val tasks = FakeRemoteTasks()
        val body = """{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}"""
        val resp = host(tasks).handle(mcpReq(body, "some-random-token-not-registered"))
        assertEquals(401, resp.status)
    }

    @Test
    fun `带 Origin 的请求一律拒绝，硬件也不例外`() {
        val tasks = FakeRemoteTasks()
        val req = HttpRequest(
            method = "POST",
            path = "/mcp",
            headers = mapOf(
                "authorization" to "Bearer $deviceToken",
                "origin" to "http://192.168.1.50:8765",
            ),
            body = """{"jsonrpc":"2.0","id":4,"method":"tools/list","params":{}}""".toByteArray(),
            remote = InetAddress.getByName("192.168.1.50"),
            source = "192.168.1.50",
        )
        assertEquals("防 DNS 重绑定，硬件也不给例外", 403, host(tasks).handle(req).status)
    }

    @Test
    fun `主人令牌仍然拿得到完整工具集`() {
        val tasks = FakeRemoteTasks()
        val names = toolsList(mainToken, tasks)
        assertTrue("主人应该能派任务", names.contains("mika_run_task"))
        assertTrue("主人的工具集非空", names.isNotEmpty())
    }
}
