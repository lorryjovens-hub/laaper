package com.wangzan101.mika.account

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Supabase Auth（GoTrue）的最小 REST 客户端（Laaper 新增）。
 *
 * **为什么不用 `supabase-kt` SDK**：
 * 我们只用到四个端点（匿名注册、密码登录、刷新、绑定邮箱）。引 SDK 会带进
 * ktor 这一整套 HTTP 栈，与项目已有的 OkHttp 并存，多一份体积、多一份版本冲突面。
 * GoTrue 的 REST 协议很稳定，直接按协议调更可控，也方便单测（MockWebServer 直接打）。
 *
 * **不抛异常**：所有结果都经 [AuthResult] 返回。调用方（ViewModel / 存储层）
 * 需要区分「网络断了」和「密码错了」——这两种失败的处理方式完全不同，
 * 用异常穿透会让调用方只能靠 catch 猜。
 */
class SupabaseAuth(
    private val baseUrl: String,
    private val anonKey: String,
    private val client: OkHttpClient = defaultClient(),
) : AuthBackend {

    override val kind: String get() = "supabase"

    /** 配置齐了才算可用；否则 App 应退化为纯本地模式（不显示登录入口）。 */
    override val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && anonKey.isNotBlank()

    /** 匿名注册。成功即得到可用的 uid —— 数据从这一刻起就按租户隔离了。 */
    override suspend fun signInAnonymously(): AuthResult = exchange(
        path = "/auth/v1/signup",
        body = """{"data":{},"gotrue_meta_security":{}}""",
        bearer = null,
    )

    /** 邮箱 + 密码登录（用于已绑定凭据的账号，跨设备场景）。 */
    override suspend fun signInWithPassword(email: String, password: String): AuthResult = exchange(
        path = "/auth/v1/token?grant_type=password",
        body = """{"email":${jsonStr(email)},"password":${jsonStr(password)}}""",
        bearer = null,
    )

    /**
     * 发手机验证码（Supabase phone OTP）。
     *
     * [phone] 必须是 E.164（`+8618681440815`）——GoTrue 会直接拒掉不带国家码的号码。
     * 中文场景的「11 位手机号 → +86」转换放在 [PhoneNumber.toE164] 里，
     * 而不是让每个调用点自己拼：拼错一次就是一条永远收不到的短信。
     *
     * 短信是花钱的，调用前必须先过 [OtpThrottle] 的两道闸（同号冷却 + 同设备日限额），
     * 否则一次误触循环就能刷掉一顿饭钱。
     */
    override suspend fun sendPhoneOtp(phone: String): OtpResult = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext OtpResult.Failed(AuthError.NotConfigured)
        val req = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/auth/v1/otp")
            .post("""{"phone":${jsonStr(phone)}}""".toRequestBody(JSON))
            .header("apikey", anonKey)
            .header("Content-Type", "application/json")
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) OtpResult.Sent(phone)
                else OtpResult.Failed(parseError(resp.code, text))
            }
        }.getOrElse { e ->
            OtpResult.Failed(
                if (e is IOException) AuthError.Network(e.message ?: "网络不可用")
                else AuthError.Malformed(e.message ?: e.javaClass.simpleName),
            )
        }
    }

    /** 验证手机验证码并登录。新号码等于注册，已存在的号码等于登录——同一个端点。 */
    override suspend fun verifyPhoneOtp(phone: String, token: String): AuthResult = exchange(
        path = "/auth/v1/verify",
        body = """{"phone":${jsonStr(phone)},"token":${jsonStr(token)},"type":"sms"}""",
        bearer = null,
    )

    /** 用 refresh token 换新会话。access token 通常 1 小时过期，别等它失效再刷。 */
    override suspend fun refresh(refreshToken: String): AuthResult = exchange(
        path = "/auth/v1/token?grant_type=refresh_token",        body = """{"refresh_token":${jsonStr(refreshToken)}}""",
        bearer = null,
    )

    /**
     * 把匿名账号绑定到邮箱。
     *
     * 注意：Supabase 默认要求点邮件里的确认链接才生效，所以这里成功只代表
     * 「确认信已发出」，不代表已绑定。[emailChangePending] 会如实告诉调用方。
     */
    override suspend fun bindEmail(accessToken: String, email: String): BindResult = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext BindResult.Failed(AuthError.NotConfigured)
        val req = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/auth/v1/user")
            .put("""{"email":${jsonStr(email)}}""".toRequestBody(JSON))
            .header("apikey", anonKey)
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "application/json")
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    BindResult.Failed(parseError(resp.code, resp.body?.string().orEmpty()))
                } else {
                    // GoTrue 在这种情况下返回 user 对象，邮箱确认仍是 pending
                    BindResult.EmailConfirmationSent(email)
                }
            }
        }.getOrElse { BindResult.Failed(AuthError.Network(it.message ?: it.javaClass.simpleName)) }
    }

    /** 退出登录。失败不致命（本地会话照样要清）。 */
    override suspend fun signOut(accessToken: String): Boolean = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext false
        val req = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/auth/v1/logout")
            .post("".toRequestBody(JSON))
            .header("apikey", anonKey)
            .header("Authorization", "Bearer $accessToken")
            .build()
        runCatching { client.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- 内部

    private suspend fun exchange(path: String, body: String, bearer: String?): AuthResult =
        withContext(Dispatchers.IO) {
            if (!isConfigured) return@withContext AuthResult.Failed(AuthError.NotConfigured)

            val builder = Request.Builder()
                .url(baseUrl.trimEnd('/') + path)
                .post(body.toRequestBody(JSON))
                .header("apikey", anonKey)
                .header("Content-Type", "application/json")
            bearer?.let { builder.header("Authorization", "Bearer $it") }

            runCatching {
                client.newCall(builder.build()).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        AuthResult.Failed(parseError(resp.code, text))
                    } else {
                        parseSession(text)?.let { AuthResult.Success(it) }
                            ?: AuthResult.Failed(AuthError.Malformed("响应里没有可用的会话"))
                    }
                }
            }.getOrElse { e ->
                AuthResult.Failed(
                    if (e is IOException) AuthError.Network(e.message ?: "网络不可用")
                    else AuthError.Malformed(e.message ?: e.javaClass.simpleName),
                )
            }
        }

    /**
     * 解析 GoTrue 的会话响应。
     *
     * `expires_in` 是秒数，转成绝对时间戳存起来——相对时间一旦落盘就失去意义，
     * 而「五分钟后再读」时你没法还原它是什么时候写的。
     */
    private fun parseSession(text: String): AccountSession? = runCatching {
        val root = Json.parseToJsonElement(text).jsonObject
        val user = root["user"]?.jsonObject ?: return null
        val userId = user["id"]?.jsonPrimitive?.content ?: return null
        val access = root["access_token"]?.jsonPrimitive?.content ?: return null

        val meta = user["user_metadata"]?.jsonObject
        val nowSec = System.currentTimeMillis() / 1000
        val expiresIn = root["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L

        AccountSession(
            identity = LaaperIdentity(
                userId = userId,
                laaperNo = meta?.get("laaper_no")?.jsonPrimitive?.content.orEmpty(),
                displayName = meta?.get("display_name")?.jsonPrimitive?.content,
                avatarUrl = meta?.get("avatar_url")?.jsonPrimitive?.content,
                identityRoot = meta?.get("identity_root")?.jsonPrimitive?.content,
            ),
            accessToken = access,
            refreshToken = root["refresh_token"]?.jsonPrimitive?.content,
            expiresAt = (nowSec + expiresIn) * 1000,
            isAnonymous = user["is_anonymous"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }.getOrNull()

    private fun parseError(code: Int, body: String): AuthError {
        val errCode = runCatching {
            Json.parseToJsonElement(body).jsonObject["error_code"]?.jsonPrimitive?.content
        }.getOrNull()
        val msg = runCatching {
            Json.parseToJsonElement(body).jsonObject["msg"]?.jsonPrimitive?.content
        }.getOrNull()
        return when {
            // 匿名登录没在后台开启——这是配置问题，不是网络问题，必须分开报
            errCode == "anonymous_provider_disabled" -> AuthError.AnonymousDisabled
            errCode == "invalid_credentials" || code == 400 -> AuthError.BadCredentials(msg)
            code == 401 || code == 403 -> AuthError.Unauthorized(msg)
            code == 429 -> AuthError.RateLimited
            code in 500..599 -> AuthError.Server(code, msg)
            else -> AuthError.Malformed(msg ?: "HTTP $code")
        }
    }

    /** JSON 字符串转义：只处理引号、反斜杠与控制字符，够用且不引入额外依赖。 */
    private fun jsonStr(s: String): String = buildString {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}

/** 登录类操作的结果。 */
sealed interface AuthResult {
    data class Success(val session: AccountSession) : AuthResult
    data class Failed(val error: AuthError) : AuthResult
}

/** 绑定邮箱的结果：发出确认信 ≠ 已绑定，分开表达。 */
sealed interface BindResult {
    data class EmailConfirmationSent(val email: String) : BindResult
    data class Failed(val error: AuthError) : BindResult
}

/** 发验证码的结果。 */
sealed interface OtpResult {
    /**
     * 验证码已经发出。
     *
     * [devCode] 只在服务端跑 mock 短信时非 null——那时验证码会随 HTTP 响应明文返回。
     * 我们把它显示在界面上，省得测试时到处翻服务端日志。
     * 生产接了真短信后这个字段永远是 null，界面自动回到「验证码已发到 138****」。
     *
     * 注意：**它不影响鉴权**。验证码对不对仍由服务端 `verifyCode()` 判定；
     * 这里只决定要不要把服务端主动告诉我们的东西显示给人看。
     */
    data class Sent(val phone: String, val devCode: String? = null) : OtpResult
    data class Failed(val error: AuthError) : OtpResult
}

/**
 * 手机号归一化。
 *
 * 规则简单但必须只写一处：带 `+` 的原样；中国 11 位手机号补 `+86`；
 * 其余当作已带国家码。**不猜测用户的意图**——猜错了就是给别人发短信。
 */
object PhoneNumber {
    /** 中国大陆手机号：1 开头，第二位 3-9，共 11 位。 */
    private val CN_MOBILE = Regex("^1[3-9]\\d{9}$")

    /** 转成 E.164；不像手机号就返回 null（宁可不发，也不要把验证码发给奇怪的东西）。 */
    fun toE164(raw: String): String? {
        val s = raw.trim().replace(" ", "").replace("-", "")
        if (s.startsWith("+")) {
            val digits = s.drop(1)
            return if (digits.length in 8..15 && digits.all { it.isDigit() }) s else null
        }
        if (CN_MOBILE.matches(s)) return "+86$s"
        return null
    }

    /** 显示用：只露前 3 后 2，中间打星。日志与界面都用这个，别把完整号码写进任何地方。 */
    fun mask(raw: String): String {
        val s = raw.trim()
        if (s.length < 6) return "***"
        return s.take(3) + "****" + s.takeLast(2)
    }
}

/**
 * 失败原因分类。
 *
 * 刻意分得细：产品上「匿名登录被后台关了」要提示管理员配置，
 * 「密码错」要提示用户重输，「网络断了」要允许重试——用一个大 `Error` 概括，
 * 上层就只能统一显示「登录失败」，那是把问题推给用户。
 */
sealed interface AuthError {
    /** 没有配置 Supabase（本地构建没填 local.properties）→ App 应走纯本地模式 */
    data object NotConfigured : AuthError

    /** 后台没开匿名登录 */
    data object AnonymousDisabled : AuthError

    data class BadCredentials(val detail: String?) : AuthError
    data class Unauthorized(val detail: String?) : AuthError
    data object RateLimited : AuthError
    data class Server(val code: Int, val detail: String?) : AuthError
    data class Network(val detail: String) : AuthError
    data class Malformed(val detail: String) : AuthError

    /** 当前账号服务不提供这个能力（比如 LAAP 账号没有匿名登录、没有手机验证码）。
     *  刻意与“失败”分开：这是“根本不存在”，不是“试过了没成功”。 */
    data class NotSupported(val detail: String) : AuthError

    /** 给用户看的一句话。 */
    fun userMessage(): String = when (this) {
        NotConfigured -> "当前版本未配置账号服务，数据只保存在本机"
        AnonymousDisabled -> "账号服务尚未开通匿名登录，请先在后台启用"
        is BadCredentials -> "邮箱或密码不正确"
        is Unauthorized -> "登录已过期，请重新登录"
        RateLimited -> "尝试太频繁，请稍后再试"
        is Server -> "服务器暂时不可用（$code）"
        is Network -> "网络连接失败，请检查网络后重试"
        is Malformed -> "服务返回了无法识别的结果"
        is NotSupported -> detail
    }
}
