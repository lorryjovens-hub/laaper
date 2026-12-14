/*
 * LcmAuth.kt
 *
 * LAAP 统一身份（小黄云版）—— 对接 mobile.laap.cn 的 Cloudflare Pages Functions。
 *
 * ── 为什么要第三个后端 ──
 *
 * 前面两个都各有硬伤：
 *   · SupabaseAuth：项目域名已经不存在了（vqvltknlyuzmfauigukk.supabase.co
 *     在 DNS 里查不到），手机验证码那条路彻底断了。
 *   · LaapAuth：连的是 laap.cn 的 Convex（/api/v1/auth），只有邮箱密码，
 *     没有手机验证码 —— 而手机号才是国内用户的默认习惯。
 *
 * 这个后端接的是 **mobile.laap.cn/api/auth**，跑在 Cloudflare Pages Functions + D1 上。
 * 它的能力最全：
 *   · 邮箱/用户名/手机号 统一登录（/unified-login，用户不用记"我用哪个注册的"）
 *   · 手机验证码全套（/phone-send、/phone-login）
 *   · 注册即发 LAAPer 编号（laap_id）
 *   · 30 天会话，D1 里只存 sha256 哈希
 *
 * ── 与 LaapAuth 的三个实质差别 ──
 *
 * 1. **没有 email**。D1 的 users 表以 username 为唯一键，注释写得很清楚：
 *    "按 username 而不是 email：D1 里 username 是唯一键"。
 *    所以 register() 的 email 参数在这里会被忽略 —— 但**不报错**，
 *    因为界面可能是从别的后端切过来的，为一个用不上的字段阻断注册不合理。
 *
 * 2. **没有 refresh**。token 有效期 30 天，服务端不提供刷新端点。
 *    到期就重新登录。这比"每 55 分钟刷一次"简单得多，也少一处会坏的齿轮。
 *
 * 3. **响应里直接带 user**。不像 LaapAuth 还要再调一次 /me。
 *    少一次往返，登录能快 100~300ms —— 这是用户能感觉到的差别。
 *
 * 端点（实测于 2026-11-12）：
 *   POST /unified-login  {identifier, password}        → {ok, token, user, laap_id, identitySource}
 *   POST /register       {username, password, displayName?} → {ok, token, user, laap_id}
 *   POST /phone-send     {phone, purpose}              → {ok, purpose, debugCode?}
 *   POST /phone-login    {phone, code}                 → {ok, token, user, laap_id}
 *   GET  /me             Bearer                        → {ok, user}
 *   POST /logout         Bearer                        → {ok}
 *
 * This file is part of LAAP Mobile, licensed under GPL v3.
 */

package com.wangzan101.mika.account

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class LcmAuth(
    /** 账号服务根地址。留空视为未配置，App 退化为纯本地模式。 */
    private val apiBase: String = DEFAULT_API_BASE,
    /**
     * 手机验证码登录开关。
     *
     * **默认关**，不是因为没有能力，而是因为服务端现在跑在 mock 短信模式：
     * `/phone-send` 会把验证码直接回显在响应里（`debugCode`）。
     * 那意味着任何人知道你手机号，就能直接登你的账号。
     *
     * 把这个开关写死在代码里「永远关」是错的——能力是真的，缺的只是一条配置。
     * 所以做成参数：服务端配好真短信（SMS_PROVIDER=aliyun）之后，
     * 把 LCM_PHONE_LOGIN_ENABLED 改成 true 就能开，不用改逻辑。
     */
    private val phoneOtpEnabled: Boolean = false,
    private val client: OkHttpClient = defaultClient(),
) : AuthBackend {

    override val kind: String get() = "lcm"

    override val isConfigured: Boolean get() = apiBase.isNotBlank()

    /** 有凭据的账号体系：没有"点一下就开个号"。 */
    override val supportsAnonymous: Boolean get() = false

    /**
     * 这个后端**有能力**做手机验证码，但当前服务端是 mock 短信模式，
     * 验证码会明文回显，所以默认不开。见构造参数 [phoneOtpEnabled] 的说明。
     */
    override val supportsPhoneOtp: Boolean get() = phoneOtpEnabled

    override val supportsRegister: Boolean get() = true

    // ── 不支持的能力 ──

    override suspend fun signInAnonymously(): AuthResult = AuthResult.Failed(
        AuthError.NotSupported("LAAP 账号需要手机号或用户名，不支持匿名开户")
    )

    override suspend fun refresh(refreshToken: String): AuthResult = AuthResult.Failed(
        AuthError.NotSupported("LAAP 账号的会话是 30 天长效，不需要刷新；过期请重新登录")
    )

    override suspend fun bindEmail(accessToken: String, email: String): BindResult = BindResult.Failed(
        AuthError.NotSupported("LAAP 账号用手机号或用户名，不绑定邮箱")
    )

    // ── 密码登录 ──

    override suspend fun signInWithPassword(account: String, password: String): AuthResult =
        withContext(Dispatchers.IO) {
            val body = JsonObject(
                mapOf(
                    // identifier 可以是用户名、邮箱、手机号 —— 用户不该被要求记住"我用哪个注册的"
                    "identifier" to JsonPrimitive(account.trim()),
                    "password" to JsonPrimitive(password),
                )
            ).toString()
            val (code, text) = post("/unified-login", body, null)
            if (code !in 200..299) return@withContext AuthResult.Failed(mapHttpError(code, text))
            authorize(text)
        }

    // ── 注册 ──

    /**
     * 注册。
     *
     * [email] 参数**被刻意忽略**：这套后端的用户表以 username 为唯一键，没有 email 列。
     * 不报错是因为界面可能是从 Supabase 那套切过来的，为一个用不上的字段阻断注册不合理。
     * 但注释写在这里，免得以后有人以为这是 bug。
     */
    override suspend fun register(username: String, email: String, password: String): AuthResult =
        withContext(Dispatchers.IO) {
            val u = username.trim()
            val e = email.trim()
            val body = JsonObject(
                mapOf(
                    "username" to JsonPrimitive(u),
                    // 统一身份（Convex）的注册契约要求 email：它是官网上找回密码的唯一凭据。
                    // 少了它服务端会直接 400「请填写邮箱」。
                    "email" to JsonPrimitive(e),
                    "password" to JsonPrimitive(password),
                    // 没填显示名就用用户名，和后端默认行为一致
                    "displayName" to JsonPrimitive(u),
                )
            ).toString()
            // 走 /unified-register 而不是 /register。
            // 后者只写本地 D1，建出来的账号在 laap.cn 统一身份里没有 convex_id——
            // 用户当天就会遇到「App 里注册完，官网登不上」。
            // 两者的区别不是实现细节，是「这个账号到底归谁」。
            val (code, text) = post("/unified-register", body, null)
            if (code !in 200..299) return@withContext AuthResult.Failed(mapHttpError(code, text))
            authorize(text)
        }

    // ── 手机验证码 ──

    override suspend fun sendPhoneOtp(phone: String): OtpResult = withContext(Dispatchers.IO) {
        if (!phoneOtpEnabled) return@withContext OtpResult.Failed(
            AuthError.NotSupported("短信服务尚未开通，请用密码登录")
        )
        val body = JsonObject(
            mapOf(
                "phone" to JsonPrimitive(phone),
                // 这个后端要显式说明用途，不同用途有不同模板与限速
                "purpose" to JsonPrimitive("login"),
            )
        ).toString()
        val (code, text) = post("/phone-send", body, null)
        if (code !in 200..299) return@withContext OtpResult.Failed(mapHttpError(code, text))
        // 服务端跑 mock 短信时（SMS_PROVIDER 未设或=mock）会把验证码放进 debugCode 回显。
        // 这里读它**只为了在界面上提示**，不改变任何鉴权逻辑：
        // 真接了短信之后响应里没这两个字段，devCode 自然是 null。
        val dev = runCatching {
            val o = json.parseToJsonElement(text).jsonObject
            if (o["_mock"]?.jsonPrimitive?.content == "true") o.str("debugCode") else null
        }.getOrNull()
        OtpResult.Sent(phone, dev)
    }

    override suspend fun verifyPhoneOtp(phone: String, token: String): AuthResult =
        withContext(Dispatchers.IO) {
            if (!phoneOtpEnabled) return@withContext AuthResult.Failed(
                AuthError.NotSupported("短信服务尚未开通，请用密码登录")
            )
            val body = JsonObject(
                mapOf(
                    "phone" to JsonPrimitive(phone),
                    "code" to JsonPrimitive(token.trim()),
                )
            ).toString()
            val (code, text) = post("/phone-login", body, null)
            if (code !in 200..299) return@withContext AuthResult.Failed(mapHttpError(code, text))
            authorize(text)
        }

    // ── 登出 ──

    override suspend fun signOut(accessToken: String): Boolean = withContext(Dispatchers.IO) {
        // 服务端登出失败不影响本地登出 —— 用户点了退出就必须退出
        runCatching { post("/logout", "{}", accessToken) }
            .getOrNull()?.let { (code, _) -> code in 200..299 } ?: false
    }

    // ── 内部 ──

    /**
     * 解析登录/注册响应。
     *
     * 这个后端的响应同时带 token 和 user，**大多数情况下不需要再调 /me**。
     *
     * 但有一条实测出来的例外（2026-11-12）：`/unified-login` 走主源 Convex 登录时，
     * 响应里**不返回 laap_id** —— 而 `/me` 里有（`LAAP-2026-0006`）。
     * 不补这一次请求的话，用户会拿到 “ac1c59ad” 这种 uid 前 8 位当编号，
     * 而他真实的 LAAPer 编号是 LAAP-2026-0006。编号是身份，不能将错就错。
     *
     * 所以：**只有缺 laap_id 时才补请求**，不是每次登录都多跑一趟。
     */
    private suspend fun authorize(text: String): AuthResult {
        val parsed = runCatching {
            val o = json.parseToJsonElement(text).jsonObject
            val token = o.str("token")
            val user = o["user"] as? JsonObject
            val id = user?.str("id")
            if (token == null || user == null || id == null) null
            else Triple(token, user, id)
        }.getOrNull()
            ?: return AuthResult.Failed(AuthError.Malformed("响应缺少 token 或 user"))

        val (token, user, id) = parsed
        var laapId = runCatching {
            json.parseToJsonElement(text).jsonObject.str("laap_id")
        }.getOrNull()

        // 主源登录路径不返 laap_id，补一次 /me —— 编号必须是真的那个
        var avatar = user.str("avatar")
        if (laapId.isNullOrBlank()) {
            fetchMe(token)?.let { me ->
                laapId = me.laapId
                if (avatar.isNullOrBlank()) avatar = me.avatar
            }
        }

        val identity = LaaperIdentity(
            userId = id,
            // 拿不到编号时退回 uid 前 8 位，而不是编一个假的 ——
            // 编号的意义就在于它可验证。
            laaperNo = laapId?.takeIf { it.isNotBlank() } ?: id.take(8),
            displayName = user.str("displayName") ?: user.str("username"),
            avatarUrl = avatar,
            identityRoot = null,
        )

        return AuthResult.Success(
            AccountSession(
                identity = identity,
                accessToken = token,
                // 服务端没有 refresh 端点，留空表示"不需要刷新"
                refreshToken = null,
                expiresAt = System.currentTimeMillis() + SESSION_TTL_MS,
                isAnonymous = false,
            )
        )
    }

    /** 补查一次用户资料。只在响应缺 laap_id 时调，失败不影响登录。 */
    // 不包 withContext：调用方（authorize）已经跑在 Dispatchers.IO 上了
    private suspend fun fetchMe(token: String): MeInfo? = runCatching {
        val (code, text) = get("/me", token)
        if (code !in 200..299) return@runCatching null
        val u = json.parseToJsonElement(text).jsonObject["user"] as? JsonObject
            ?: return@runCatching null
        MeInfo(laapId = u.str("laap_id"), avatar = u.str("avatar"))
    }.getOrNull()

    private data class MeInfo(val laapId: String?, val avatar: String?)

    private fun mapHttpError(code: Int, text: String): AuthError {
        val msg = extractMessage(text)
        return when {
            // 网络层失败没有状态码，用 -1 传上来（见 execute）
            code == -1 -> AuthError.Network(msg ?: "网络不可用")
            code == 401 || code == 403 -> AuthError.BadCredentials(msg)
            code == 429 -> AuthError.RateLimited
            else -> AuthError.Server(code, msg)
        }
    }

    /** 这个后端的错误格式是 {ok:false, error:"..."}，不是 message。 */
    private fun extractMessage(text: String): String? = runCatching {
        val o = json.parseToJsonElement(text).jsonObject
        o.str("error") ?: o.str("message")
    }.getOrNull()

    private fun post(path: String, json: String, bearer: String?): Pair<Int, String> {
        val req = Request.Builder()
            .url(apiBase + path)
            .post(json.toRequestBody(JSON_MEDIA))
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .build()
        return execute(req)
    }

    private fun execute(req: Request): Pair<Int, String> = try {
        client.newCall(req).execute().use { resp -> resp.code to (resp.body?.string() ?: "") }
    } catch (e: IOException) {
        // 网络失败没有 HTTP 状态码：用 -1 表示，让上层能区分"没连上"和"服务端拒绝"
        -1 to (e.message ?: "network error")
    }

    private fun get(path: String, bearer: String?): Pair<Int, String> {
        val req = Request.Builder()
            .url(apiBase + path)
            .get()
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .build()
        return execute(req)
    }

    companion object {
        /** 小黄云上的账号服务。换域名只改这一处。 */
        const val DEFAULT_API_BASE = "https://www.mobile.laap.cn/api/auth"

        /**
         * 会话有效期，与服务端 SESSION_TTL_MS 保持一致（30 天）。
         *
         * 服务端没有 refresh 端点，所以这个值只用于界面上提示"还有多久要重新登录"，
         * 不用于触发刷新。写错不会导致登录失效——真正的失效由服务端 401 决定。
         */
        private const val SESSION_TTL_MS = 30L * 24 * 3600 * 1000

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}

/** 与 LaapAuth 里同名但作用域不同：这里是 LcmAuth 的私有扩展。 */
private fun JsonObject.str(key: String): String? =
    runCatching {
        this[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
    }.getOrNull()
