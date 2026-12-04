package com.wangzan101.mika.account

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * LcmAuth 的测试。
 *
 * 用 MockWebServer 模拟 mobile.laap.cn/api/auth 的真实响应形状 ——
 * **夹具必须照抄线上实测的样子**，否则测的只是自己想当然的格式。
 *
 * 线上实测（2026-11-12）：
 *   注册  → {ok, token, user:{id,username,displayName}, laap_id}（201）
 *   手机登录 → {ok, token, user:{id,username,displayName,phone}, laap_id}
 *   发码  → {ok, purpose, debugCode?, _mock?}
 *   错误  → {ok:false, error:"..."}
 */
class LcmAuthTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun auth() = LcmAuth(
        apiBase = server.url("/api/auth").toString().trimEnd('/'),
        // 测试里显式开启：这些用例验的是「服务端能力实现对不对」，
        // 而默认关闭是产品层的安全开关（服务端还是 mock 短信），两者不是一回事。
        phoneOtpEnabled = true,
    )

    // ── 能力声明 ──────────────────────────────────────────

    @Test
    fun `声明支持手机验证码`() {
        // 这条是这个后端存在的理由：前两个后端都给不了手机号登录
        assertTrue(auth().supportsPhoneOtp)
    }

    @Test
    fun `不声明支持匿名`() {
        // LAAP 账号必须有凭据，匿名 uid 在跨端会分裂成两个不同的人
        assertFalse(auth().supportsAnonymous)
    }

    @Test
    fun `支持注册`() {
        assertTrue(auth().supportsRegister)
    }

    @Test
    fun `空地址视为未配置`() {
        assertFalse(LcmAuth(apiBase = "").isConfigured)
    }

    @Test
    fun `kind 是 lcm`() {
        assertEquals("lcm", auth().kind)
    }

    // ── 密码登录 ──────────────────────────────────────────

    @Test
    fun `登录成功解析出 token 和身份`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"ok":true,"token":"tok-abc123",
                 "identitySource":"local","degraded":false,
                 "user":{"id":"u-1","username":"lorry","displayName":"Lorry"},
                 "laap_id":"LAAP-AGENT-00001"}
                """.trimIndent()
            )
        )

        val r = auth().signInWithPassword("lorry", "secret123")
        assertTrue(r is AuthResult.Success)
        val s = (r as AuthResult.Success).session

        assertEquals("tok-abc123", s.accessToken)
        assertEquals("u-1", s.identity.userId)
        assertEquals("Lorry", s.identity.displayName)
        // LAAPer 编号来自服务端，不是编的
        assertEquals("LAAP-AGENT-00001", s.identity.laaperNo)
        // 有凭据的账号永远不是匿名
        assertFalse(s.isAnonymous)
        // 没有 refresh：这个后端不提供刷新端点
        assertNull(s.refreshToken)
    }

    @Test
    fun `登录请求发的是 identifier 不是 username`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        auth().signInWithPassword("13800000000", "pw")

        val req = server.takeRequest()
        assertEquals("/api/auth/unified-login", req.path)
        val body = req.body.readUtf8()
        // 用户不该被要求记住「我用哪个注册的」，所以字段是 identifier
        assertTrue("body=$body", body.contains("\"identifier\""))
        assertFalse("body=$body", body.contains("\"username_or_email\""))
    }

    @Test
    fun `密码错误映射成 BadCredentials`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"ok":false,"error":"账号或密码不正确"}""")
        )
        val r = auth().signInWithPassword("lorry", "wrong")
        assertTrue(r is AuthResult.Failed)
        assertTrue((r as AuthResult.Failed).error is AuthError.BadCredentials)
    }

    @Test
    fun `限流映射成 RateLimited`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(429)
                .setBody("""{"ok":false,"error":"尝试太频繁"}""")
        )
        val r = auth().signInWithPassword("lorry", "pw")
        assertTrue((r as AuthResult.Failed).error is AuthError.RateLimited)
    }

    // ── 注册 ──────────────────────────────────────────────

    @Test
    fun `注册成功`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """
                {"ok":true,"token":"tok-new",
                 "user":{"id":"u-2","username":"newbie","displayName":"newbie"},
                 "laap_id":"LAAP-AGENT-00042"}
                """.trimIndent()
            )
        )
        val r = auth().register("newbie", "无关的@example.com", "password123")
        assertTrue(r is AuthResult.Success)
        assertEquals("LAAP-AGENT-00042", (r as AuthResult.Success).session.identity.laaperNo)
    }

    @Test
    fun `注册不把 email 发给后端`() = runTest {
        // 这套后端的 users 表以 username 为唯一键，根本没有 email 列。
        // 发过去只会被忽略，不如不发 —— 免得以后有人看到日志以为"email 生效了"。
        server.enqueue(MockResponse().setResponseCode(201).setBody(okBody()))
        auth().register("newbie", "someone@example.com", "password123")

        val body = server.takeRequest().body.readUtf8()
        assertFalse("body=$body", body.contains("someone@example.com"))
        assertFalse("body=$body", body.contains("\"email\""))
    }

    @Test
    fun `用户名被占用映射成 Server 409`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("""{"ok":false,"error":"用户名已被占用"}""")
        )
        val r = auth().register("lorry", "", "password123")
        val e = (r as AuthResult.Failed).error
        assertTrue(e is AuthError.Server)
        assertEquals(409, (e as AuthError.Server).code)
    }

    // ── 手机验证码 ────────────────────────────────────────

    @Test
    fun `发验证码成功`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"ok":true,"purpose":"login","debugCode":"430778","_mock":true}""")
        )
        val r = auth().sendPhoneOtp("+8613800000000")
        assertTrue(r is OtpResult.Sent)

        val body = server.takeRequest().body.readUtf8()
        assertTrue("body=$body", body.contains("\"phone\""))
        // 用途要显式说明：不同用途有不同模板与限速
        assertTrue("body=$body", body.contains("\"purpose\""))
    }

    @Test
    fun `发验证码被限速`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(429)
                .setBody("""{"ok":false,"error":"60 秒内只能发一条"}""")
        )
        val r = auth().sendPhoneOtp("+8613800000000")
        assertTrue((r as OtpResult.Failed).error is AuthError.RateLimited)
    }

    @Test
    fun `验证码登录成功`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"ok":true,"token":"tok-phone",
                 "user":{"id":"u-3","username":"13800000000","displayName":"用户8000","phone":"+8613800000000"},
                 "laap_id":"LAAP-AGENT-00099"}
                """.trimIndent()
            )
        )
        val r = auth().verifyPhoneOtp("+8613800000000", "430778")
        assertTrue(r is AuthResult.Success)
        val s = (r as AuthResult.Success).session
        assertEquals("tok-phone", s.accessToken)
        assertEquals("LAAP-AGENT-00099", s.identity.laaperNo)

        val body = server.takeRequest().body.readUtf8()
        assertTrue("body=$body", body.contains("430778"))
    }

    @Test
    fun `验证码错误`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"ok":false,"error":"验证码不正确"}""")
        )
        val r = auth().verifyPhoneOtp("+8613800000000", "000000")
        assertTrue((r as AuthResult.Failed).error is AuthError.BadCredentials)
    }

    // ── 不接受的能力 ──────────────────────────────────────

    @Test
    fun `刷新明确说不支持`() = runTest {
        // 30 天长效会话，服务端没提供刷新端点。
        // 说清楚「不需要」，比返回一个网络错误让人以为服务挂了强。
        val r = auth().refresh("whatever")
        assertTrue(r is AuthResult.Failed)
        assertTrue((r as AuthResult.Failed).error is AuthError.NotSupported)
    }

    @Test
    fun `匿名登录明确说不支持`() = runTest {
        val r = auth().signInAnonymously()
        assertTrue((r as AuthResult.Failed).error is AuthError.NotSupported)
    }

    @Test
    fun `绑邮箱明确说不支持`() = runTest {
        val r = auth().bindEmail("tok", "a@b.com")
        assertTrue((r as BindResult.Failed).error is AuthError.NotSupported)
    }

    // ── 异常与边界 ────────────────────────────────────────

    @Test
    fun `响应缺 token 报 Malformed`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"user":{"id":"u"}}"""))
        val r = auth().signInWithPassword("x", "y")
        assertTrue((r as AuthResult.Failed).error is AuthError.Malformed)
    }

    @Test
    fun `响应缺 user 报 Malformed`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"token":"t"}"""))
        val r = auth().signInWithPassword("x", "y")
        assertTrue((r as AuthResult.Failed).error is AuthError.Malformed)
    }

    @Test
    fun `没有 laap_id 时退回 uid 前八位`() = runTest {
        // 不编一个假的编号：编号的意义就在于可验证，编出来等于骗人
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"token":"t","user":{"id":"abcdef1234567890","username":"x"}}"""
            )
        )
        // 缺 laap_id 时会补调 /me —— 这次 /me 也拿不到，才退回 uid
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"user":{"id":"abcdef1234567890"}}"""))
        val r = auth().signInWithPassword("x", "y") as AuthResult.Success
        assertEquals("abcdef12", r.session.identity.laaperNo)
    }

    @Test
    fun `主源登录不返 laap_id 时补调 me 拿到真编号`() = runTest {
        // 这是线上实测出来的真问题（2026-11-12）：
        // /unified-login 走 Convex 主源登录时，响应里没有 laap_id，但 /me 里有。
        // 不补这一次，用户会拿到 uid 前 8 位，而他真实编号是 LAAP-2026-0006。
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"ok":true,"token":"tok-convex","identitySource":"convex",
                 "user":{"id":"ac1c59ad-d63d-41e0-838a-c07f7d7f0b0b","username":"lorry","displayName":"lorry"}}
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"ok":true,"user":{"id":"ac1c59ad-d63d-41e0-838a-c07f7d7f0b0b","username":"lorry",
                 "displayName":"lorry","role":"admin","phone":"17744637667",
                 "laap_id":"LAAP-2026-0006","avatar":"/api/avatar?u=ac1c59ad"}}
                """.trimIndent()
            )
        )

        val r = auth().signInWithPassword("lorry", "pw") as AuthResult.Success

        assertEquals("LAAP-2026-0006", r.session.identity.laaperNo)
        // 头像也从 /me 补上了
        assertEquals("/api/avatar?u=ac1c59ad", r.session.identity.avatarUrl)

        // 确认真的补了一次 /me
        server.takeRequest() // /unified-login
        val meReq = server.takeRequest()
        assertEquals("/api/auth/me", meReq.path)
    }

    @Test
    fun `响应已带 laap_id 时不额外调 me`() = runTest {
        // 每次登录都多跑一趟 /me 是浪费：手机登录路径的响应本来就有 laap_id
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"token":"t","user":{"id":"u-1","username":"x"},"laap_id":"LAAP-2026-0099"}"""
            )
        )
        val r = auth().signInWithPassword("x", "y") as AuthResult.Success
        assertEquals("LAAP-2026-0099", r.session.identity.laaperNo)

        server.takeRequest() // /unified-login
        // 第二个请求应该是 null（没发出过）
        assertNull(server.takeRequest(1, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun `服务端 500 映射成 Server`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"ok":false,"error":"内部错误"}"""))
        val r = auth().signInWithPassword("x", "y")
        val e = (r as AuthResult.Failed).error
        assertTrue(e is AuthError.Server)
        assertEquals(500, (e as AuthError.Server).code)
    }

    @Test
    fun `连不上时是 Network 不是 Server`() = runTest {
        // 关键区分：网络断和服务器拒绝是两回事，前者该允许重试
        server.shutdown()
        val r = auth().signInWithPassword("x", "y")
        assertTrue((r as AuthResult.Failed).error is AuthError.Network)
    }

    @Test
    fun `登出失败不影响本地登出`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        // 用户点了退出就必须退出，服务端拒绝也不能拦
        auth().signOut("tok")
        // 走到这里没抛异常就算通过（返回值只作参考）
        assertTrue(true)
    }

    private fun okBody() = """
        {"ok":true,"token":"tok","user":{"id":"u-1","username":"x","displayName":"X"},"laap_id":"LAAP-AGENT-00001"}
    """.trimIndent()
}

