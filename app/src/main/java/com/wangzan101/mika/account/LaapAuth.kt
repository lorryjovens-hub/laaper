/*
 * LaapAuth.kt
 *
 * LAAP 统一身份（laap.cn / D1）的认证实现。
 *
 * ── 为什么要有第二个后端 ──
 * 用户在主站注册的账号，到了手机 App 里应该就是同一个人。
 * Supabase 那套是 Laaper 早期自建的（手机 OTP），和主站没有映射关系；
 * 有了这个后端，同一个邮箱在主站、网关、App 里指的是同一个 uid。
 *
 * ── 能力差异必须显式 ──
 * LAAP 账号是**有凭据的账号**：没有匿名登录，也没有手机验证码。
 * 这不是"还没做"，是设计选择——匿名 uid 在跨端场景下会分裂成互不相干的两个人。
 * 所以这三个方法直接返回 NotSupported，而不是假装试试再失败。
 *
 * 端点（实测于 2026-11-24）：
 *   POST /api/v1/auth/login     {username_or_email, password} → {access_token, refresh_token, token_type}
 *   POST /api/v1/auth/register  {username, email, password}   → 同上
 *   POST /api/v1/auth/refresh   {refresh_token}               → 同上（旧 refresh 立刻作废）
 *   GET  /api/v1/auth/me        Bearer                        → {id, username, email, laap_id, is_active, ...}
 *   POST /api/v1/auth/logout    {refresh_token}               → {ok: true}
 *
 * This file is part of LAAP Mobile, licensed under GPL v3.
 */

package com.wangzan101.mika.account

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class LaapAuth(
    /** 账号服务的根地址。留空即视为未配置，App 退化为纯本地模式。 */
    private val apiBase: String = DEFAULT_API_BASE,
    private val client: OkHttpClient = defaultClient(),
) : AuthBackend {

    override val kind: String get() = "laap"

    override val isConfigured: Boolean get() = apiBase.isNotBlank()

    /** LAAP 账号必须有凭据：没有"点一下就开个号"这回事。 */
    override val supportsAnonymous: Boolean get() = false

    /** 手机验证码走的是 Supabase 那条线，LAAP 侧没有。 */
    override val supportsPhoneOtp: Boolean get() = false

    override val supportsRegister: Boolean get() = true

    // ── 不支持的能力：说清楚为什么，不要让人以为网络出了问题 ──

    override suspend fun signInAnonymously(): AuthResult = AuthResult.Failed(
        AuthError.NotSupported("LAAP 账号需要邮箱或用户名，不支持匿名开户")
    )

    override suspend fun sendPhoneOtp(phone: String): OtpResult = OtpResult.Failed(
        AuthError.NotSupported("LAAP 账号暂不支持手机验证码，请用邮箱密码登录")
    )

    override suspend fun verifyPhoneOtp(phone: String, token: String): AuthResult = AuthResult.Failed(
        AuthError.NotSupported("LAAP 账号暂不支持手机验证码，请用邮箱密码登录")
    )

    override suspend fun bindEmail(accessToken: String, email: String): BindResult = BindResult.Failed(
        AuthError.NotSupported("LAAP 账号的邮箱在注册时确定，修改请到官网")
    )

    // ── 真正干活的部分 ──

    override suspend fun signInWithPassword(account: String, password: String): AuthResult =
        withContext(Dispatchers.IO) {
            val body = JsonObject(
                mapOf(
                    "username_or_email" to JsonStr(account.trim()),
                    "password" to JsonStr(password),
                )
            ).toString()
            val (code, text) = post("/login", body, null)
            if (code !in 200..299) return@withContext AuthResult.Failed(mapHttpError(code, text))
            authorize(text)
        }

    override suspend fun register(username: String, email: String, password: String): AuthResult =
        withContext(Dispatchers.IO) {
            val body = JsonObject(
                mapOf(
                    "username" to JsonStr(username.trim()),
                    "email" to JsonStr(email.trim()),
                    "password" to JsonStr(password),
                )
            ).toString()
            val (code, text) = post("/register", body, null)
            if (code !in 200..299) return@withContext AuthResult.Failed(mapHttpError(code, text))
            authorize(text)
        }

    override suspend fun refresh(refreshToken: String): AuthResult = withContext(Dispatchers.IO) {
        val body = JsonObject(mapOf("refresh_token" to JsonStr(refreshToken))).toString()
        val (code, text) = post("/refresh", body, null)
        if (code !in 200..299) return@withContext AuthResult.Failed(mapHttpError(code, text))
        // refresh 只回令牌，不回用户信息——身份沿用当前会话里的那份
        val tokens = parseTokens(text) ?: return@withContext AuthResult.Failed(AuthError.Malformed("刷新响应缺少令牌"))
        val identity = fetchIdentity(tokens.accessToken)
            ?: return@withContext AuthResult.Failed(AuthError.Malformed("无法读取账号资料"))
        AuthResult.Success(sessionOf(identity, tokens))
    }

    override suspend fun signOut(accessToken: String): Boolean = withContext(Dispatchers.IO) {
        // 服务端登出失败不影响本地登出——用户点了退出就必须退出
        runCatching { post("/logout", "{}", accessToken) }
            .getOrNull()?.let { (code, _) -> code in 200..299 } ?: false
    }

    // ── 内部 ──

    private data class Tokens(val accessToken: String, val refreshToken: String?)

    /** 登录/注册成功后：拿令牌再去取一次资料，组装成 App 认识的会话。 */
    private fun authorize(tokenJson: String): AuthResult {
        val tokens = parseTokens(tokenJson)
            ?: return AuthResult.Failed(AuthError.Malformed("登录响应缺少令牌"))
        val identity = fetchIdentity(tokens.accessToken)
            ?: return AuthResult.Failed(AuthError.Malformed("无法读取账号资料"))
        return AuthResult.Success(sessionOf(identity, tokens))
    }

    private fun sessionOf(identity: LaaperIdentity, tokens: Tokens): AccountSession {
        val exp = jwtExpiryMillis(tokens.accessToken)
            ?: (System.currentTimeMillis() + DEFAULT_TTL_MS)
        return AccountSession(
            identity = identity,
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken,
            expiresAt = exp,
            // LAAP 账号一定有凭据，所以永远不是匿名
            isAnonymous = false,
        )
    }

    private fun fetchIdentity(accessToken: String): LaaperIdentity? {
        val (code, text) = get("/me", accessToken)
        if (code !in 200..299) return null
        return runCatching {
            val o = json.parseToJsonElement(text).jsonObject
            val id = o.str("id") ?: return null
            // laaper_no 优先用服务端签发的 laaper_id，其次 laap_id（LAAP-2026-XXXX），最后退回 uid 前 8 位
            val no = o.str("laaper_id") ?: o.str("laap_id") ?: id.take(8)
            LaaperIdentity(
                userId = id,
                laaperNo = no,
                displayName = o.str("display_name") ?: o.str("username"),
                avatarUrl = o.str("avatar"),
                identityRoot = null,
            )
        }.getOrNull()
    }

    private fun parseTokens(text: String): Tokens? = runCatching {
        val o = json.parseToJsonElement(text).jsonObject
        val at = o.str("access_token") ?: return null
        Tokens(at, o.str("refresh_token"))
    }.getOrNull()

    private fun mapHttpError(code: Int, text: String): AuthError {
        val msg = runCatching {
            json.parseToJsonElement(text).jsonObject.str("error")
                ?: json.parseToJsonElement(text).jsonObject.str("message")
        }.getOrNull()
        return when (code) {
            401, 403 -> AuthError.BadCredentials(msg)
            429 -> AuthError.RateLimited
            in 400..499 -> AuthError.Server(code, msg)
            in 500..599 -> AuthError.Server(code, msg)
            else -> AuthError.Server(code, msg)
        }
    }

    private fun post(path: String, json: String, bearer: String?): Pair<Int, String> {
        val req = Request.Builder()
            .url(apiBase + path)
            .post(json.toRequestBody(JSON_MEDIA))
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .build()
        return execute(req)
    }

    private fun get(path: String, bearer: String?): Pair<Int, String> {
        val req = Request.Builder()
            .url(apiBase + path)
            .get()
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .build()
        return execute(req)
    }

    private fun execute(req: Request): Pair<Int, String> = try {
        client.newCall(req).execute().use { resp -> resp.code to (resp.body?.string() ?: "") }
    } catch (e: IOException) {
        // 网络层失败没有 HTTP 状态码：用 0 表示，让上层能区分"没连上"和"服务端拒绝"
        -1 to (e.message ?: "network error")
    }

    companion object {
        /** 统一身份服务的默认地址。换域名只改这一处。 */
        const val DEFAULT_API_BASE = "https://www.laap.cn/api/v1/auth"

        /** 解不出 exp 时的保守估计（比服务端 1 小时略短，提前刷新）。 */
        private const val DEFAULT_TTL_MS = 55 * 60 * 1000L

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        /**
         * 从 JWT 里读 exp（毫秒）。
         *
         * 不引 JWT 库：只需要一个字段，而多一个依赖就多一份要跟着升级的东西。
         * 解析失败返回 null，调用方用 DEFAULT_TTL_MS 兜底——**宁可早刷新，不要晚**。
         */
        internal fun jwtExpiryMillis(token: String): Long? = runCatching {
            val parts = token.split('.')
            if (parts.size != 3) return null
            val payload = String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
            val exp = Regex("\"exp\"\\s*:\\s*(\\d+)").find(payload)?.groupValues?.get(1)?.toLongOrNull()
            exp?.times(1000)
        }.getOrNull()
    }
}

// ── 小工具：让上面的业务代码读起来像伪代码 ──

private fun JsonObject.str(key: String): String? =
    runCatching { this[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" } }.getOrNull()

private fun JsonStr(value: String) = kotlinx.serialization.json.JsonPrimitive(value)
