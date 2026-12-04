package com.wangzan101.mika.hardware

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 硬件桌宠注册表的行为契约。
 *
 * 这组测试守的是「一台桌上的小设备能对手机做什么」的边界。
 * 其中最要紧的两条：
 * - **令牌明文不落盘**（文件里必须是哈希）
 * - **吊销立即生效**（不用重启、不用等缓存过期）
 */
class HardwareStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_700_000_000_000L

    private fun store(file: File = File(tmp.root, "hw.json")) =
        HardwareStore(file = file, cipher = null, clock = { now })

    private fun paired(s: HardwareStore, name: String = "桌面小黄"): PairResult.Ok {
        val code = s.newPairingCode()
        return s.pair(code.code, name, "esp32-s3", listOf("display")) as PairResult.Ok
    }

    @Test
    fun `配对码是 6 位数字且首位不为 0`() {
        val s = store()
        repeat(20) {
            val code = s.newPairingCode().code
            assertEquals("应是 6 位", 6, code.length)
            assertTrue("应全是数字", code.all { it.isDigit() })
            assertNotEquals("首位不能是 0", '0', code[0])
        }
    }

    @Test
    fun `配对成功返回令牌与设备，默认权限不含屏幕`() {
        val s = store()
        val r = paired(s)

        assertTrue("令牌应足够长", r.token.length >= 32)
        assertTrue("设备 id 带前缀", r.device.id.startsWith("hw_"))
        assertEquals("桌面小黄", r.device.name)
        assertTrue("默认应能派任务", HardwareScope.Tasks in r.device.scopeSet)
        assertTrue("默认应能看状态", HardwareScope.Status in r.device.scopeSet)
        // 最要紧的一条：默认**不给**看屏幕内容
        assertFalse("默认不给看屏幕摘要", HardwareScope.Observe in r.device.scopeSet)
    }

    @Test
    fun `配对码只能用一次`() {
        val s = store()
        val code = s.newPairingCode()
        assertTrue(s.pair(code.code, "a", "esp32", emptyList()) is PairResult.Ok)

        val second = s.pair(code.code, "b", "esp32", emptyList())
        assertTrue(second is PairResult.Rejected)
        assertEquals(404, (second as PairResult.Rejected).status)
    }

    @Test
    fun `配对码五分钟后过期`() {
        val s = store()
        val code = s.newPairingCode()
        now += HardwareStore.PAIRING_TTL_MS + 1

        val r = s.pair(code.code, "a", "esp32", emptyList())
        assertTrue(r is PairResult.Rejected)
        assertEquals(404, (r as PairResult.Rejected).status)
    }

    @Test
    fun `乱猜配对码会被冷却`() {
        val s = store()
        val code = s.newPairingCode()
        repeat(HardwareStore.MAX_PAIR_FAILURES) {
            s.pair("000000", "x", "y", emptyList(), source = "10.0.0.9")
        }
        // 冷却期间即使输入正确的码也要被挡（否则等于告诉攻击者「这回猜对了」）
        val r = s.pair(code.code, "a", "esp32", emptyList(), source = "10.0.0.9")
        assertTrue(r is PairResult.Rejected)
        assertEquals(429, (r as PairResult.Rejected).status)
    }

    @Test
    fun `令牌能认出设备，乱写的令牌认不出`() {
        val s = store()
        val r = paired(s)

        val found = s.authenticate(r.token)
        assertEquals(r.device.id, found?.id)
        assertNull("随便一串不该被认", s.authenticate("not-a-real-token-at-all"))
        assertNull("空令牌", s.authenticate(""))
        assertNull("null", s.authenticate(null))
    }

    @Test
    fun `吊销后令牌立即失效`() {
        val s = store()
        val r = paired(s)
        assertEquals(r.device.id, s.authenticate(r.token)?.id)

        s.revoke(r.device.id)

        assertNull("吊销必须立刻生效", s.authenticate(r.token))
        // 而且设备还在列表里（用户能看到它被吊销了，而不是凭空消失）
        assertTrue(s.devices().any { it.id == r.device.id && it.revoked })
    }

    @Test
    fun `令牌明文不落盘，文件里只有哈希`() {
        val file = File(tmp.root, "hw-secret.json")
        val s = store(file)
        val r = paired(s)

        val text = file.readText()
        assertFalse("文件里不能出现令牌明文", text.contains(r.token))
        assertTrue("应该存了 64 位十六进制哈希", Regex("[0-9a-f]{64}").containsMatchIn(text))
    }

    @Test
    fun `权限可以逐项开关`() {
        val s = store()
        val r = paired(s)

        s.setScopes(r.device.id, setOf(HardwareScope.Status, HardwareScope.Observe))
        val d = s.devices().first { it.id == r.device.id }

        assertTrue(HardwareScope.Observe in d.scopeSet)
        assertFalse("关掉的权限要真的没了", HardwareScope.Tasks in d.scopeSet)
    }

    @Test
    fun `在线判定靠心跳时间，90 秒没动静算掉线`() {
        val s = store()
        val r = paired(s)

        var d = s.devices().first { it.id == r.device.id }
        assertTrue("刚配对应在线", d.isOnline(now))

        now += HardwareDevice.ONLINE_WINDOW_MS + 1
        d = s.devices().first { it.id == r.device.id }
        assertFalse("超时算离线", d.isOnline(now))

        s.touch(r.device.id)
        d = s.devices().first { it.id == r.device.id }
        assertTrue("心跳后回到在线", d.isOnline(now))
    }

    @Test
    fun `设备表落盘，重建实例后仍认得出`() {
        val file = File(tmp.root, "hw-persist.json")
        val s1 = store(file)
        val r = paired(s1)

        val s2 = HardwareStore(file = file, cipher = null, clock = { now })
        assertEquals("重启后令牌仍有效", r.device.id, s2.authenticate(r.token)?.id)
    }

    @Test
    fun `删除设备后令牌失效且不在列表里`() {
        val s = store()
        val r = paired(s)

        s.remove(r.device.id)

        assertNull(s.authenticate(r.token))
        assertTrue(s.devices().isEmpty())
    }

    @Test
    fun `文件损坏时降级为空表，不让 App 打不开`() {
        val file = File(tmp.root, "hw-broken.json")
        file.writeText("{ 坏掉的 JSON")

        val s = store(file)
        assertTrue(s.devices().isEmpty())
        // 而且还能继续用（重新配对不受影响）
        assertTrue(s.pair(s.newPairingCode().code, "a", "esp32", emptyList()) is PairResult.Ok)
    }
}
