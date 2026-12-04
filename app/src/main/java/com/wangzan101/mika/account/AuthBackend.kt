/*
 * AuthBackend.kt
 *
 * 认证后端的契约。存在的理由只有一个：**同一套账号界面，底下可以接不同的认证服务**。
 *
 * 现在有两个实现：
 *   - [SupabaseAuth]  GoTrue：匿名登录、手机 OTP、邮箱密码。
 *   - [LaapAuth]      LAAP 统一身份（laap.cn 的 D1）：邮箱/用户名 + 密码。
 *
 * 为什么值得抽这一层：两种后端的差别不在协议细节，而在**能力集合**——
 * LAAP 没有匿名登录，也没有手机验证码；Supabase 没有 LAAP 账号。
 * 把这些差异用 `supportsXxx` 显式表达出来，界面就能按能力渲染按钮，
 * 而不是点了以后弹一句“该功能不可用”。
 *
 * This file is part of LAAP Mobile, licensed under GPL v3.
 */

package com.wangzan101.mika.account

/**
 * 认证后端。
 *
 * 所有方法都是 suspend，实现里自己做线程切换——调用方不该关心这个。
 */
interface AuthBackend {

    /** 后端可用吗（配置齐了没）。false 时 App 退化为纯本地模式。 */
    val isConfigured: Boolean

    /** 后端标识，用于日志与界面提示："supabase" / "laap"。 */
    val kind: String

    /** 支持"不填任何东西就先开个号"吗。LAAP 不支持——账号必须有凭据。 */
    val supportsAnonymous: Boolean get() = true

    /** 支持手机验证码吗。LAAP 目前不支持。 */
    val supportsPhoneOtp: Boolean get() = true

    /** 支持自助注册吗。Supabase 是"注册即登录"，LAAP 也是。 */
    val supportsRegister: Boolean get() = false

    suspend fun signInAnonymously(): AuthResult

    /**
     * 用一个"账号"加密码登录。
     *
     * 参数名叫 [account] 而不是 email：LAAP 允许用用户名登录，
     * Supabase 只认邮箱——把差异留在实现里，别让界面限制死。
     */
    suspend fun signInWithPassword(account: String, password: String): AuthResult

    /** 注册。不支持的后端返回 [AuthError.NotSupported]。 */
    suspend fun register(username: String, email: String, password: String): AuthResult =
        AuthResult.Failed(AuthError.NotSupported("当前账号服务不支持注册"))

    suspend fun sendPhoneOtp(phone: String): OtpResult

    suspend fun verifyPhoneOtp(phone: String, token: String): AuthResult

    suspend fun refresh(refreshToken: String): AuthResult

    suspend fun bindEmail(accessToken: String, email: String): BindResult

    suspend fun signOut(accessToken: String): Boolean
}
