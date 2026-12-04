package com.wangzan101.mika.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 验证码限流的行为契约。
 *
 * 这组测试守的是钱：一条短信按条计费，闸失灵就是账单。
 * 所以每道闸都要有一条"该拒的时候真的拒了"的用例，
 * 而不是只测"正常情况下能通过"。
 */
class OtpThrottleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_700_000_000_000L   // 固定时钟，避免测试依赖真实时间

    private fun throttle(file: File = File(tmp.root, "otp.json")) =
        OtpThrottle(file) { now }

    private val phone = "+8618681440815"

    @Test
    fun `首次发送允许`() {
        val t = throttle()
        assertTrue(t.check(phone).allowed)
    }

    @Test
    fun `60 秒内同号重发被拒，并给出等待秒数`() {
        val t = throttle()
        t.record(phone)

        val d = t.check(phone)
        assertFalse(d.allowed)
        assertEquals(OtpThrottle.Verdict.Cooldown, d.verdict)
        assertTrue("应告知还要等几秒", d.waitSeconds > 0)
    }

    @Test
    fun `冷却过后可以再发`() {
        val t = throttle()
        t.record(phone)
        now += OtpThrottle.COOLDOWN_MS + 1
        assertTrue(t.check(phone).allowed)
    }

    @Test
    fun `同号每小时最多五次`() {
        val t = throttle()
        repeat(OtpThrottle.PER_PHONE_PER_HOUR) {
            t.record(phone)
            now += OtpThrottle.COOLDOWN_MS + 1   // 每次都在冷却之外
        }
        val d = t.check(phone)
        assertFalse(d.allowed)
        assertEquals(OtpThrottle.Verdict.HourlyLimit, d.verdict)
    }

    @Test
    fun `整机每日上限能挡住刷号`() {
        val t = throttle()
        // 用不同号码填满每日额度（模拟有人拿它刷别人的号）
        repeat(OtpThrottle.PER_DEVICE_PER_DAY) { i ->
            val other = "+86186814408%02d".format(i)
            t.record(other)
            now += OtpThrottle.COOLDOWN_MS + 1
        }
        val d = t.check("+8618681440899")
        assertFalse("整机额度用尽后应拒绝", d.allowed)
        assertEquals(OtpThrottle.Verdict.DailyLimit, d.verdict)
    }

    @Test
    fun `计数落盘，重建实例后限额仍生效`() {
        val file = File(tmp.root, "otp-persist.json")
        val t1 = throttle(file)
        t1.record(phone)

        // 模拟进程被杀后重启：同一文件、新的实例
        val t2 = OtpThrottle(file) { now }
        assertFalse("重启不该绕过冷却", t2.check(phone).allowed)
    }

    @Test
    fun `文件损坏时降级为允许，不把用户永久锁死`() {
        val file = File(tmp.root, "broken.json")
        file.writeText("{ 这不是合法 JSON")

        val t = throttle(file)
        assertTrue("坏文件应视为全新状态", t.check(phone).allowed)
    }

    @Test
    fun `剩余次数随发送递减`() {
        val t = throttle()
        assertEquals(OtpThrottle.PER_DEVICE_PER_DAY, t.remainingToday())
        t.record(phone)
        assertEquals(OtpThrottle.PER_DEVICE_PER_DAY - 1, t.remainingToday())
    }

    @Test
    fun `手机号归一化：11 位补国家码，带加号原样保留`() {
        assertEquals("+8618681440815", PhoneNumber.toE164("18681440815"))
        assertEquals("+8618681440815", PhoneNumber.toE164("186 8144 0815"))
        assertEquals("+8618681440815", PhoneNumber.toE164("+8618681440815"))
        // 不像手机号的一律拒绝——宁可不发，也不要发给奇怪的东西
        assertEquals(null, PhoneNumber.toE164("12345"))
        assertEquals(null, PhoneNumber.toE164("abc"))
        assertEquals(null, PhoneNumber.toE164(""))
    }

    @Test
    fun `号码脱敏只露前三后二`() {
        val masked = PhoneNumber.mask("18681440815")
        assertTrue("不能露完整号码", !masked.contains("8144"))
        assertTrue(masked.startsWith("186"))
        assertTrue(masked.endsWith("15"))
    }
}
