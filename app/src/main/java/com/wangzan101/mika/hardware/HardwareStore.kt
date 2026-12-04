package com.wangzan101.mika.hardware

import com.wangzan101.mika.settings.KeyCipher
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * 硬件桌宠权限范围。
 *
 * **这里没有「操作屏幕」这一项，是刻意的。** 桌宠是一台摆在桌上的小东西，
 * 它需要的是"让手机替我办事"和"告诉我手机怎么样了"，不是"替我点屏幕"。
 * 把它没有的能力从枚举里删掉，比在别处写 if 判断更可靠——
 * 没写进类型里的权限，代码里就不可能误开。
 */
enum class HardwareScope(val id: String, val label: String, val description: String) {
    Status("status", "查看状态", "电量、当前任务、在线与否"),
    Tasks("tasks", "派发任务", "让手机执行一件事并回传结果"),
    Speak("speak", "语音播报", "让手机念一句话"),
    Observe("observe", "查看屏幕摘要", "读取当前屏幕的文字摘要（较敏感，默认关闭）"),
    ;

    companion object {
        /** 新设备默认拿到这三项——够干正经事，又碰不到屏幕内容。 */
        val DEFAULT = listOf(Status, Tasks, Speak)

        fun of(id: String): HardwareScope? = entries.firstOrNull { it.id == id }
    }
}

/**
 * 一台已配对的硬件设备。
 *
 * **令牌本身不在这里**——只留它的 SHA-256。服务端没有能力反推出令牌，
 * 所以「设备丢了想找回令牌」这件事在设计上就是不可能的，只能重新配对。
 * 这是安全和便利之间必须选安全的一处。
 */
@Serializable
data class HardwareDevice(
    val id: String,
    val name: String,
    val model: String = "",
    val caps: List<String> = emptyList(),
    @SerialName("token_sha256") val tokenSha256: String,
    val scopes: List<String> = emptyList(),
    @SerialName("created_at") val createdAt: Long,
    @SerialName("last_seen_at") val lastSeenAt: Long? = null,
    val revoked: Boolean = false,
) {
    /** 解析成枚举。遇到不认识的 scope 直接跳过——老版本设备表兼容新代码。 */
    val scopeSet: Set<HardwareScope>
        get() = scopes.mapNotNull(HardwareScope::of).toSet()

    /** 在线判定：90 秒没心跳就算掉线。不靠"连接还在"，那会造成假在线。 */
    fun isOnline(now: Long): Boolean = !revoked && lastSeenAt != null && now - lastSeenAt <= ONLINE_WINDOW_MS

    companion object {
        const val ONLINE_WINDOW_MS = 90_000L
    }
}

/** 配对码。只在内存里活 5 分钟，不落盘——落盘的配对码等于给攻击者多留一条路。 */
data class PairingCode(val code: String, val expiresAt: Long)

sealed interface PairResult {
    data class Ok(val token: String, val device: HardwareDevice) : PairResult
    data class Rejected(val status: Int, val code: String, val message: String) : PairResult
}

/**
 * 硬件设备注册表（Laaper 新增）。
 *
 * 三件必须做对的事：
 *
 * 1. **令牌只存哈希。** 明文只在配对成功那一次返回给设备，此后服务端也没有它。
 * 2. **配对码一次性且短命。** 5 分钟、用掉即废。配对码是人类可读的 6 位数字，
 *    必然弱——所以它的价值必须靠"时间短 + 用一次"来压，而不是靠长度。
 * 3. **校验走常量时间比较。** 按字符提前 return 会泄漏前缀信息，
 *    攻击者可以逐位试出来。
 */
class HardwareStore(
    private val file: File,
    private val cipher: KeyCipher? = null,
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::currentTimeMillis,
) {

    @Serializable
    private data class State(
        val devices: List<HardwareDevice> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    /** 当前活着的配对码。key = code */
    private val pending = HashMap<String, Long>()

    /** 配对失败计数：来源 → (次数, 锁定到) */
    private val pairFailures = HashMap<String, PairFailures>()
    private data class PairFailures(var count: Int, var lockedUntil: Long)

    // ------------------------------------------------------------ 配对码

    /**
     * 生成一个配对码。
     *
     * 6 位数字，**首位不为 0**（否则用户输入时容易被前导零搞糊涂，
     * 也会让"012345"这种码看起来像格式错误）。
     */
    @Synchronized
    fun newPairingCode(): PairingCode {
        purgeExpired()
        var code: String
        do {
            // 用索引取字符：SecureRandom 是 java.security 的，不是 kotlin.random.Random，
            // 不能直接传给 CharRange.random()。索引写法两种都能用，也不用做适配。
            val digits = "123456789"
            val rest = "0123456789"
            code = buildString {
                append(digits[random.nextInt(digits.length)])
                repeat(5) { append(rest[random.nextInt(rest.length)]) }
            }
        } while (pending.containsKey(code))
        val expiresAt = clock() + PAIRING_TTL_MS
        pending[code] = expiresAt
        return PairingCode(code, expiresAt)
    }

    /** 当前是否有未用完的配对码（界面用）。 */
    @Synchronized
    fun pendingCode(): PairingCode? {
        purgeExpired()
        return pending.entries.minByOrNull { it.value }?.let { PairingCode(it.key, it.value) }
    }

    @Synchronized
    fun cancelPairing() = pending.clear()

    // ------------------------------------------------------------ 配对

    /**
     * 设备用配对码换取令牌。
     *
     * @param source 请求来源标识（IP），用于失败限流；猜码是要挡的
     */
    @Synchronized
    fun pair(
        code: String,
        name: String,
        model: String,
        caps: List<String>,
        source: String = "",
    ): PairResult {
        val now = clock()

        // 先看是不是在冷却
        pairFailures[source]?.let { f ->
            if (f.lockedUntil > now) {
                val sec = ((f.lockedUntil - now + 999) / 1000).coerceAtLeast(1)
                return PairResult.Rejected(429, "too_many_attempts", "尝试太多次，请 ${sec} 秒后再试")
            }
        }

        purgeExpired()
        val expiresAt = pending[code.trim()]
        if (expiresAt == null) {
            recordFailure(source, now)
            return PairResult.Rejected(404, "pairing_not_found", "配对码不存在或已过期")
        }
        if (expiresAt <= now) {
            pending.remove(code.trim())
            recordFailure(source, now)
            return PairResult.Rejected(410, "pairing_expired", "配对码已过期，请在手机上重新生成")
        }

        // 用掉即废
        pending.remove(code.trim())
        synchronized(pairFailures) { pairFailures.remove(source) }

        val token = newToken()
        val device = HardwareDevice(
            id = "hw_" + hex(8),
            name = name.trim().take(32).ifBlank { "未命名设备" },
            model = model.trim().take(32),
            caps = caps.take(8).map { it.take(16) },
            tokenSha256 = sha256(token),
            scopes = HardwareScope.DEFAULT.map { it.id },
            createdAt = now,
            lastSeenAt = now,
        )
        write(read().let { st -> st.copy(devices = st.devices + device) })
        return PairResult.Ok(token, device)
    }

    // ------------------------------------------------------------ 令牌

    /**
     * 用令牌找到设备。找不到、已吊销、格式不对，一律 null。
     *
     * 比较走常量时间：先算哈希再比字节，且不提前 return 不匹配的位。
     */
    @Synchronized
    fun authenticate(token: String?): HardwareDevice? {
        if (token.isNullOrBlank() || token.length < 16) return null
        val h = sha256(token)
        var found: HardwareDevice? = null
        // 遍历全部而不是命中就 return —— 命中即返回会让"第几个匹配"泄漏时间
        for (d in read().devices) {
            if (!d.revoked && constantTimeEquals(d.tokenSha256, h)) found = d
        }
        return found
    }

    @Synchronized
    fun touch(deviceId: String) {
        val now = clock()
        val s = read()
        write(s.copy(devices = s.devices.map { if (it.id == deviceId) it.copy(lastSeenAt = now) else it }))
    }

    @Synchronized
    fun revoke(deviceId: String) {
        val s = read()
        write(s.copy(devices = s.devices.map { if (it.id == deviceId) it.copy(revoked = true) else it }))
    }

    @Synchronized
    fun remove(deviceId: String) {
        val s = read()
        write(s.copy(devices = s.devices.filterNot { it.id == deviceId }))
    }

    @Synchronized
    fun rename(deviceId: String, name: String) {
        val s = read()
        write(s.copy(devices = s.devices.map {
            if (it.id == deviceId) it.copy(name = name.trim().take(32)) else it
        }))
    }

    @Synchronized
    fun setScopes(deviceId: String, scopes: Set<HardwareScope>) {
        val s = read()
        val ids = scopes.map { it.id }
        write(s.copy(devices = s.devices.map { if (it.id == deviceId) it.copy(scopes = ids) else it }))
    }

    fun devices(): List<HardwareDevice> = read().devices

    // ------------------------------------------------------------ 内部

    private fun purgeExpired() {
        val now = clock()
        pending.entries.removeAll { it.value <= now }
    }

    private fun recordFailure(source: String, now: Long) {
        synchronized(pairFailures) {
            val f = pairFailures.getOrPut(source) { PairFailures(0, 0) }
            f.count += 1
            if (f.count >= MAX_PAIR_FAILURES) {
                f.lockedUntil = now + PAIR_LOCK_MS
                f.count = 0
            }
        }
    }

    private fun newToken(): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun hex(n: Int): String {
        val b = ByteArray(n).also(random::nextBytes)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun sha256(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    /** 常量时间比较：长度不同也走完整循环，不早退。 */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        var diff = x.size xor y.size
        val n = maxOf(x.size, y.size)
        for (i in 0 until n) {
            val xb = if (i < x.size) x[i].toInt() else 0
            val yb = if (i < y.size) y[i].toInt() else 0
            diff = diff or (xb xor yb)
        }
        return diff == 0
    }

    private fun read(): State {
        if (!file.exists()) return State()
        return runCatching {
            val bytes = file.readBytes()
            val text = cipher?.let { String(it.decrypt(bytes), Charsets.UTF_8) } ?: String(bytes, Charsets.UTF_8)
            json.decodeFromString<State>(text)
        }.getOrElse { State() }   // 读坏了当空表：宁可丢列表，也不要让 App 打不开
    }

    private fun write(s: State) {
        runCatching {
            file.parentFile?.mkdirs()
            val text = json.encodeToString(State.serializer(), s)
            val bytes = cipher?.encrypt(text.toByteArray(Charsets.UTF_8)) ?: text.toByteArray(Charsets.UTF_8)
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    companion object {
        const val PAIRING_TTL_MS = 5 * 60_000L
        const val MAX_PAIR_FAILURES = 5
        const val PAIR_LOCK_MS = 60_000L
    }
}
