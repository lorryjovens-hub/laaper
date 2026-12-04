package com.wangzan101.mika.account

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * GoTrue 客户端的协议契约。
 *
 * 为什么值得测：登录是「一旦坏了用户就完全用不了」的路径，而且失败原因很多
 * （后台没开匿名、密码错、token 过期、网络断）。这些分支如果没有测试，
 * 上线后只能靠用户报「登录不上」来发现，而且分不清是哪一种。
 */
class SupabaseAuthTest {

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

    private fun auth() = SupabaseAuth(server.url("/").toString(), "test-anon-key")

    private fun sessionJson(
        id: String = "f722e7b1-1bf0-497d-b1ae-46978e4e3a79",
        anonymous: Boolean = true,
        laaperNo: String = "LAAP-AGENT-00001",
        refresh: String? = "refresh-token-value",
        expiresIn: Long = 3600,
    ) = """
        {
          "access_token": "access-token-value",
          "token_type": "bearer",
          "expires_in": $expiresIn,
          ${if (refresh != null) "\"refresh_token\": \"$refresh\"," else ""}
          "user": {
            "id": "$id",
            "is_anonymous": $anonymous,
            "user_metadata": { "laaper_no": "$laaperNo" }
          }
        }
    """.trimIndent()

    @Test
    fun `匿名登录成功，解析出会话、编号与匿名标记`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sessionJson()))

        val result = auth().signInAnonymously()

        assertTrue("应为成功", result is AuthResult.Success)
        val s = (result as AuthResult.Success).session
        assertEquals("access-token-value", s.accessToken)
        assertEquals("refresh-token-value", s.refreshToken)
        assertEquals("LAAP-AGENT-00001", s.identity.laaperNo)
        assertTrue("匿名会话必须标记为匿名", s.isAnonymous)
        assertEquals("f722e7b1-1bf0-497d-b1ae-46978e4e3a79", s.identity.userId)

        // 到期时间应是绝对时间戳（相对秒数一旦落盘就没法还原）
        assertTrue("expiresAt 应为未来的绝对时间戳", s.expiresAt > System.currentTimeMillis())
        assertFalse("刚拿到的会话不该需要立刻刷新", s.needsRefresh(System.currentTimeMillis()))
    }

    @Test
    fun `请求带上了 apikey 与正确的路径`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sessionJson()))

        auth().signInAnonymously()

        val req = server.takeRequest()
        assertEquals("/auth/v1/signup", req.path)
        assertEquals("test-anon-key", req.getHeader("apikey"))
        assertTrue("body 应含 gotrue_meta_security", req.body.readUtf8().contains("gotrue_meta_security"))
    }

    @Test
    fun `后台没开匿名登录时，报的是配置问题而不是网络问题`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(422).setBody(
                """{"code":422,"error_code":"anonymous_provider_disabled","msg":"Anonymous sign-ins are disabled"}""",
            ),
        )

        val result = auth().signInAnonymously()

        assertTrue(result is AuthResult.Failed)
        assertEquals(AuthError.AnonymousDisabled, (result as AuthResult.Failed).error)
        assertTrue("提示应指向后台配置", result.error.userMessage().contains("匿名登录"))
    }

    @Test
    fun `密码错误与网络失败必须能区分`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                """{"code":400,"error_code":"invalid_credentials","msg":"Invalid login credentials"}""",
            ),
        )
        val bad = auth().signInWithPassword("a@b.c", "wrong")
        assertTrue("应为凭据错误", (bad as AuthResult.Failed).error is AuthError.BadCredentials)
        assertTrue("提示应让用户重输", bad.error.userMessage().contains("密码"))

        // 网络层：直接指向一个已关闭的端口
        val offline = SupabaseAuth("http://127.0.0.1:1", "k")
        val net = offline.signInAnonymously()
        assertTrue("应为网络错误", (net as AuthResult.Failed).error is AuthError.Network)
    }

    @Test
    fun `刷新会话会带上 refresh_token`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sessionJson(refresh = "new-refresh")))

        val result = auth().refresh("old-refresh-token")

        assertTrue(result is AuthResult.Success)
        assertEquals("new-refresh", (result as AuthResult.Success).session.refreshToken)
        val req = server.takeRequest()
        assertEquals("/auth/v1/token?grant_type=refresh_token", req.path)
        assertTrue(req.body.readUtf8().contains("old-refresh-token"))
    }

    @Test
    fun `绑定邮箱只代表确认信已发出，不代表已绑定`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"u1","email":"new@example.com"}"""))

        val result = auth().bindEmail("access-token", "new@example.com")

        assertTrue("应是「已发确认信」而不是「已绑定」", result is BindResult.EmailConfirmationSent)
        assertEquals("new@example.com", (result as BindResult.EmailConfirmationSent).email)
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/auth/v1/user", req.path)
        assertEquals("Bearer access-token", req.getHeader("Authorization"))
    }

    @Test
    fun `未配置时所有调用都直接失败，不发起网络请求`() = runTest {
        val empty = SupabaseAuth("", "")
        assertFalse(empty.isConfigured)

        val r = empty.signInAnonymously()
        assertEquals(AuthError.NotConfigured, (r as AuthResult.Failed).error)
        assertNull("不该发请求", server.takeRequest(1, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `服务端 5xx 与限流分别归类`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"msg":"boom"}"""))
        val serverErr = auth().signInAnonymously()
        assertTrue((serverErr as AuthResult.Failed).error is AuthError.Server)

        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"msg":"too many"}"""))
        val limited = auth().signInAnonymously()
        assertTrue((limited as AuthResult.Failed).error is AuthError.RateLimited)
    }
}
