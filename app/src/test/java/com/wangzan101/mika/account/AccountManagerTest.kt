package com.wangzan101.mika.account

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.advanceUntilIdle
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
import java.util.concurrent.TimeUnit

/**
 * 账号状态机的行为契约。
 *
 * 这组测试里最重要的是「刷新失败不该登出」那两条——它们是产品灾难的分界线：
 * 一个坐地铁断网的用户，回来发现被登出、数据看不见，会直接怀疑产品把数据弄丢了。
 *
 * 所有初始状态都通过 `FakeStore.saved + restore()` 建立，**不用反射碰私有字段**：
 * 反射能让测试通过，也能让测试通过得毫无意义（字段改名后测试还绿）。
 */
class AccountManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var store: FakeStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = FakeStore()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun auth() = SupabaseAuth(server.url("/").toString(), "test-anon-key")

    private fun futureSession(
        expiresInMs: Long = 30 * 60_000L,
        anonymous: Boolean = true,
    ) = AccountSession(
        identity = LaaperIdentity("u-1", "LAAP-AGENT-00001"),
        accessToken = "at-1",
        refreshToken = "rt-1",
        expiresAt = System.currentTimeMillis() + expiresInMs,
        isAnonymous = anonymous,
    )

    private fun expiredSession() = futureSession(expiresInMs = -1)

    private fun sessionJson(expiresIn: Long = 3600, anonymous: Boolean = true, refresh: String? = "rt-1") = """
        {"access_token":"at-1","token_type":"bearer","expires_in":$expiresIn,
         ${if (refresh != null) "\"refresh_token\":\"$refresh\"," else ""}
         "user":{"id":"u-1","is_anonymous":$anonymous,"user_metadata":{"laaper_no":"LAAP-AGENT-00001"}}}
    """.trimIndent()

    @Test
    fun `冷启动没有会话时处于本地模式`() {
        val m = AccountManager(auth(), store, CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        m.restore()
        assertEquals(AccountState.Local, m.state.value)
        assertNull("本地模式下不该有会话", m.session)
    }

    @Test
    fun `开启账号后进入已登录，并且会话被落盘`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sessionJson()))
        val m = AccountManager(auth(), store, this)

        val err = m.enableAnonymous()

        assertNull("应无错误", err)
        val s = m.state.value
        assertTrue("应进入已登录状态", s is AccountState.SignedIn)
        assertEquals("LAAP-AGENT-00001", (s as AccountState.SignedIn).identity.laaperNo)
        assertFalse("匿名账号不能跨设备同步", s.canSync)
        assertNotNull("会话应写入存储", store.saved)
        assertEquals("u-1", store.saved?.identity?.userId)
    }

    @Test
    fun `绑定邮箱之后才具备跨设备同步资格`() {
        assertFalse("匿名时不能同步", AccountState.SignedIn(futureSession()).canSync)
        assertTrue("绑定后应可同步", AccountState.SignedIn(futureSession(anonymous = false)).canSync)
    }

    @Test
    fun `会话未临近过期时不发刷新请求`() = runTest {
        store.saved = futureSession()
        val m = AccountManager(auth(), store, this)
        m.restore()

        val s = m.refreshIfNeeded()

        assertEquals("at-1", s?.accessToken)
        assertNull("不该发任何请求", server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `刷新遇到网络失败时保留会话，绝不登出`() = runTest {
        store.saved = expiredSession()
        // 指向关闭的端口，模拟断网
        val m = AccountManager(SupabaseAuth("http://127.0.0.1:1", "k"), store, this)
        m.restore()

        val result = m.refreshIfNeeded()

        assertEquals("会话必须保留", "u-1", result?.identity?.userId)
        assertTrue("状态仍是已登录", m.state.value is AccountState.SignedIn)
        assertTrue("错误归为网络类", m.lastError.value is AuthError.Network)
        assertNotNull("本地会话不能被清", store.saved)
    }

    @Test
    fun `刷新被判无权时登出并清本地会话`() = runTest {
        store.saved = expiredSession()
        server.enqueue(
            MockResponse().setResponseCode(401).setBody(
                """{"code":401,"error_code":"invalid_token","msg":"Invalid Refresh Token"}""",
            ),
        )
        val m = AccountManager(auth(), store, this)
        m.restore()

        val result = m.refreshIfNeeded()

        assertNull("无权时返回空会话", result)
        assertEquals("应回到本地模式", AccountState.Local, m.state.value)
        assertNull("本地会话应被清除", store.saved)
    }

    @Test
    fun `刷新成功会换上新令牌并落盘`() = runTest {
        store.saved = expiredSession()
        server.enqueue(MockResponse().setResponseCode(200).setBody(sessionJson(refresh = "rt-2")))
        val m = AccountManager(auth(), store, this)
        m.restore()

        val s = m.refreshIfNeeded()

        assertEquals("at-1", s?.accessToken)
        assertEquals("rt-2", s?.refreshToken)
        assertEquals("新令牌要落盘", "rt-2", store.saved?.refreshToken)
    }

    @Test
    fun `登出后回到本地模式且清除本地会话`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(sessionJson()))
        server.enqueue(MockResponse().setResponseCode(204))   // logout
        val m = AccountManager(auth(), store, this)
        m.enableAnonymous()

        m.signOut()

        assertEquals(AccountState.Local, m.state.value)
        assertNull(store.saved)
    }

    @Test
    fun `登出时服务端不可达也要完成本地登出`() = runTest {
        store.saved = futureSession()
        val m = AccountManager(SupabaseAuth("http://127.0.0.1:1", "k"), store, this)
        m.restore()

        m.signOut()

        assertEquals("用户点了登出就必须登出", AccountState.Local, m.state.value)
        assertNull(store.saved)
    }

    @Test
    fun `未配置账号服务时开启账号直接返回配置错误`() = runTest {
        val m = AccountManager(SupabaseAuth("", ""), store, this)
        assertFalse(m.isAvailable)

        assertEquals(AuthError.NotConfigured, m.enableAnonymous())
        assertNull("不该发请求", server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `恢复会话是同步可用的，刷新在后台发起`() = runTest {
        store.saved = expiredSession()
        server.enqueue(MockResponse().setResponseCode(200).setBody(sessionJson(refresh = "rt-9")))
        val m = AccountManager(auth(), store, this)

        m.restore()

        // restore 立即返回：UI 拿到的状态已经是已登录（token 可能是旧的，但不影响首屏）
        assertTrue("恢复后立刻就是已登录", m.state.value is AccountState.SignedIn)

        // 后台确实发出了刷新请求。
        // 注意：这里不能用 advanceUntilIdle() 等结果——它只推进虚拟时间，
        // 而真实网络请求跑在 IO 调度器上，虚拟时间推多快它都不会变快。
        // 「刷新成功后令牌换新」由「刷新成功会换上新令牌并落盘」那条单独覆盖。
        advanceUntilIdle()
        val req = server.takeRequest(3, TimeUnit.SECONDS)
        assertNotNull("后台应发起刷新请求", req)
        assertTrue("应是 refresh_token 授权", req!!.path.orEmpty().contains("grant_type=refresh_token"))
    }

    /** 内存版存储，替代依赖 Android Keystore 的 [AccountStore]。 */
    private class FakeStore : SessionStore {
        var saved: AccountSession? = null
        override fun load(): AccountSession? = saved
        override fun save(session: AccountSession) { saved = session }
        override fun clear() { saved = null }
    }
}
