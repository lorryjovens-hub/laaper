package com.wangzan101.mika.ui.auth

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.wangzan101.mika.account.AccountManager
import com.wangzan101.mika.account.AccountSession
import com.wangzan101.mika.account.AuthBackend
import com.wangzan101.mika.account.AuthError
import com.wangzan101.mika.account.AuthResult
import com.wangzan101.mika.account.BindResult
import com.wangzan101.mika.account.OtpResult
import com.wangzan101.mika.account.OtpThrottle
import com.wangzan101.mika.account.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * 登录界面的截图测试。
 *
 * 用 Paparazzi：**在 JVM 上把 Compose 渲染成 PNG**，不需要手机、不需要模拟器。
 * 改完 UI 跑一条命令就能看到图，不用等装包。
 *
 *   ./gradlew :app:recordPaparazziDebug    生成/更新截图
 *   ./gradlew :app:verifyPaparazziDebug    跟基准图对比（回归检测）
 *
 * 产物：app/src/test/snapshots/images/
 *
 * ## 为什么要截「阶段」而不是只截一张
 *
 * AuthScreen 有四个阶段（手机号 / 验证码 / 密码 / 注册），
 * 而**第一个显示的阶段取决于后端能力** —— 手机验证码不可用就直接进密码。
 * 所以这里用不同能力的假后端，分别截出用户实际会看到的每一屏。
 */
class AuthScreenScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(softButtons = false),
        theme = "android:Theme.Material.NoActionBar",
        showSystemUi = false,
    )

    // ── 假的依赖（不碰网络、不碰 Keystore）────────────────

    /** 只记录被调了什么，永远返回失败——截图不需要真的登录。 */
    private class FakeBackend(
        override val supportsPhoneOtp: Boolean = false,
        override val supportsRegister: Boolean = true,
    ) : AuthBackend {
        override val isConfigured: Boolean get() = true
        override val kind: String get() = "fake"
        override suspend fun signInAnonymously(): AuthResult =
            AuthResult.Failed(AuthError.NotSupported("fake"))
        override suspend fun signInWithPassword(account: String, password: String): AuthResult =
            AuthResult.Failed(AuthError.BadCredentials(null))
        override suspend fun sendPhoneOtp(phone: String): OtpResult =
            OtpResult.Failed(AuthError.NotSupported("fake"))
        override suspend fun verifyPhoneOtp(phone: String, token: String): AuthResult =
            AuthResult.Failed(AuthError.BadCredentials(null))
        override suspend fun refresh(refreshToken: String): AuthResult =
            AuthResult.Failed(AuthError.NotSupported("fake"))
        override suspend fun bindEmail(accessToken: String, email: String): BindResult =
            BindResult.Failed(AuthError.NotSupported("fake"))
        override suspend fun signOut(accessToken: String): Boolean = true
    }

    private class FakeStore : SessionStore {
        private var saved: AccountSession? = null
        override fun load(): AccountSession? = saved
        override fun save(session: AccountSession) { saved = session }
        override fun clear() { saved = null }
    }

    private fun manager(phoneOtp: Boolean) = AccountManager(
        auth = FakeBackend(supportsPhoneOtp = phoneOtp),
        store = FakeStore(),
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    /** 限流器要一个真实文件；用临时文件，测完不清理也没关系（在 build 目录下）。 */
    private fun throttle() = OtpThrottle(
        file = File(System.getProperty("java.io.tmpdir"), "laaper-screenshot-otp.json"),
    )

    // ── 截图 ──────────────────────────────────────────────

    /**
     * 密码登录页 —— **这是当前默认进来看到的那一屏**。
     *
     * 因为现在后端是 lcm，而手机验证码因为服务端还是 mock 短信被关掉了，
     * 所以 supportsPhoneOtp=false → 直接进密码阶段。
     */
    @Test
    fun 密码登录页() {
        paparazzi.snapshot(name = "auth-1-password") {
            AuthScreen(
                account = manager(phoneOtp = false),
                throttle = throttle(),
                onBack = {},
                onDone = {},
            )
        }
    }

    /** 手机号页 —— 短信服务开通后用户看到的第一屏。 */
    @Test
    fun 手机号页() {
        paparazzi.snapshot(name = "auth-2-phone") {
            AuthScreen(
                account = manager(phoneOtp = true),
                throttle = throttle(),
                onBack = {},
                onDone = {},
            )
        }
    }
}
