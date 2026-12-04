package com.wangzan101.mika.account

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 验证码发送节流（Laaper 新增）。
 *
 * **这不是体验优化，是止损。** 短信按条计费，一条一个价；一个卡在循环里的
 * "发送失败自动重试"，或者用户手抖连点，会在几秒内烧掉真金白银。
 * 所以在发请求之前就把闸设好，而不是等账单来了再说。
 *
 * 三道闸：
 * 1. **同号码冷却** 60 秒——正常用户不需要更频繁。
 * 2. **同号码每小时** 5 次——防止反复点。
 * 3. **整机每日** 10 次——防止有人拿这个当免费的短信网关刷别人的号。
 *
 * 状态落盘：进程被杀、手机重启，计数要还在。否则重启一下就能绕过限额，
 * 那限额就是纸糊的。
 *
 * 为什么不用服务器侧限流就好：服务器侧当然也要（Supabase 自带），
 * 但客户端这道闸的价值是**根本不发那个请求**——省下的不只是一个调用，
 * 还有被限流后的错误提示与用户重试带来的下一轮请求。
 */
class OtpThrottle(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    @Serializable
    private data class State(
        /** 号码 → 上次发送的毫秒时间戳 */
        val lastSentAt: Map<String, Long> = emptyMap(),
        /** 号码 → 本小时的发送次数与窗口起点 */
        val hourly: Map<String, Bucket> = emptyMap(),
        /** 整机：今日已发次数与日期键（yyyy-MM-dd） */
        val dayKey: String = "",
        val dayCount: Int = 0,
    )

    @Serializable
    private data class Bucket(val windowStart: Long = 0, val count: Int = 0)

    enum class Verdict {
        /** 可以发 */
        Allow,

        /** 同号码冷却中，`waitSeconds` 是还要等的秒数 */
        Cooldown,

        /** 本小时该号码次数用尽 */
        HourlyLimit,

        /** 整机今日次数用尽 */
        DailyLimit,
    }

    data class Decision(val verdict: Verdict, val waitSeconds: Int = 0) {
        val allowed: Boolean get() = verdict == Verdict.Allow
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun check(phone: String): Decision {
        val now = clock()
        val s = read()

        val last = s.lastSentAt[phone]
        if (last != null && now - last < COOLDOWN_MS) {
            val wait = ((COOLDOWN_MS - (now - last)) / 1000).toInt().coerceAtLeast(1)
            return Decision(Verdict.Cooldown, wait)
        }

        val bucket = s.hourly[phone]
        if (bucket != null && now - bucket.windowStart < HOUR_MS && bucket.count >= PER_PHONE_PER_HOUR) {
            val wait = ((HOUR_MS - (now - bucket.windowStart)) / 1000).toInt().coerceAtLeast(1)
            return Decision(Verdict.HourlyLimit, wait)
        }

        if (s.dayKey == todayKey(now) && s.dayCount >= PER_DEVICE_PER_DAY) {
            return Decision(Verdict.DailyLimit)
        }

        return Decision(Verdict.Allow)
    }

    /** 记录一次成功的发送。**只在服务端真的接受后再调**，失败不该占用额度。 */
    fun record(phone: String) {
        val now = clock()
        val s = read()

        val bucket = s.hourly[phone]
        val newBucket = if (bucket == null || now - bucket.windowStart >= HOUR_MS) {
            Bucket(now, 1)
        } else {
            bucket.copy(count = bucket.count + 1)
        }

        val today = todayKey(now)
        val newDayCount = if (s.dayKey == today) s.dayCount + 1 else 1

        write(
            s.copy(
                lastSentAt = s.lastSentAt + (phone to now),
                hourly = s.hourly + (phone to newBucket),
                dayKey = today,
                dayCount = newDayCount,
            ),
        )
    }

    /** 剩余可发次数（调试与设置页展示用）。 */
    fun remainingToday(): Int {
        val s = read()
        return if (s.dayKey == todayKey(clock())) (PER_DEVICE_PER_DAY - s.dayCount).coerceAtLeast(0)
        else PER_DEVICE_PER_DAY
    }

    private fun todayKey(now: Long): String {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        return "%04d-%02d-%02d".format(
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH),
        )
    }

    private fun read(): State {
        if (!file.exists()) return State()
        return runCatching { json.decodeFromString<State>(file.readText()) }
            // 读坏了当成全新状态：宁可多放一次，也不要因为文件损坏而永久锁死用户
            .getOrElse { State() }
    }

    private fun write(s: State) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(State.serializer(), s))
        }
    }

    companion object {
        const val COOLDOWN_MS = 60_000L
        const val HOUR_MS = 3_600_000L
        const val PER_PHONE_PER_HOUR = 5
        const val PER_DEVICE_PER_DAY = 10

        fun create(file: File) = OtpThrottle(file)
    }
}
