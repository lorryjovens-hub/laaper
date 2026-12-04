package com.wangzan101.mika.account

import com.wangzan101.mika.settings.AesGcmKeyCipher
import com.wangzan101.mika.settings.KeyCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * AccountStore 的行为契约。
 *
 * 为什么这些测试重要：会话文件里装着 access/refresh token，一旦落盘是明文，
 * 等于把账号交给任何能读到 App 私有目录的人（root、备份、取证工具）。
 * 所以「写进文件的内容不含明文」必须被断言，而不是靠注释声称。
 */
class AccountStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 纯 JVM 可用的 KeyCipher：AES/GCM + 内存密钥（真机上是 Keystore 托管）。 */
    private fun testCipher(): KeyCipher {
        val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return AesGcmKeyCipher { key }
    }

    private fun sampleSession(anonymous: Boolean = false) = AccountSession(
        identity = LaaperIdentity(
            userId = "0b8e6c1a-5f2d-4a77-9c31-2f9c8f1a4d10",
            laaperNo = "LAAP-AGENT-00042",
            displayName = "lorry",
            identityRoot = "root-abc",
        ),
        accessToken = "ACCESS-TOKEN-PLAINTEXT-MARKER",
        refreshToken = "REFRESH-TOKEN-PLAINTEXT-MARKER",
        expiresAt = 1_800_000_000_000L,
        isAnonymous = anonymous,
        deviceId = "device-1",
    )

    @Test
    fun `保存后再读回，字段一个不差`() {
        val file = File(tmp.root, "session.bin")
        val store = AccountStore(file, testCipher())
        val session = sampleSession()

        store.save(session)
        val loaded = store.load()

        assertNotNull("应能读回会话", loaded)
        assertEquals(session, loaded)
    }

    @Test
    fun `落盘内容是密文，不含任何凭据明文`() {
        val file = File(tmp.root, "session.bin")
        val store = AccountStore(file, testCipher())

        store.save(sampleSession())

        val raw = file.readBytes()
        val asText = raw.toString(Charsets.ISO_8859_1)
        assertFalse("文件里不该出现 access token 明文", asText.contains("ACCESS-TOKEN-PLAINTEXT-MARKER"))
        assertFalse("文件里不该出现 refresh token 明文", asText.contains("REFRESH-TOKEN-PLAINTEXT-MARKER"))
        assertFalse("文件里不该出现用户名明文", asText.contains("lorry"))
        assertTrue("密文不应为空", raw.isNotEmpty())
    }

    @Test
    fun `换一把密钥就解不开——证明密钥真的是密钥`() {
        val file = File(tmp.root, "session.bin")
        AccountStore(file, testCipher()).save(sampleSession())

        // 另一台设备（另一把 Keystore 密钥）拿到同一个文件
        val other = AccountStore(file, testCipher())
        assertNull("别的密钥不该能解开", other.load())
    }

    @Test
    fun `登出后读不到，且文件被清掉`() {
        val file = File(tmp.root, "session.bin")
        val store = AccountStore(file, testCipher())
        store.save(sampleSession())
        assertTrue(file.exists())

        store.clear()

        assertNull(store.load())
        assertFalse("会话文件应被删除", file.exists())
    }

    @Test
    fun `文件损坏时返回未登录，但不删文件`() {
        val file = File(tmp.root, "session.bin")
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        val store = AccountStore(file, testCipher())

        assertNull("坏文件应视为未登录", store.load())
        assertTrue("坏文件是排查线索，不该被删", file.exists())
    }

    @Test
    fun `匿名会话能存能读，且标记为匿名`() {
        val file = File(tmp.root, "session.bin")
        val store = AccountStore(file, testCipher())
        store.save(sampleSession(anonymous = true))

        val loaded = store.load()
        assertNotNull(loaded)
        assertTrue("匿名会话必须被标记为匿名", loaded!!.isAnonymous)
        assertEquals("LAAP-AGENT-00042", loaded.identity.laaperNo)
    }

    @Test
    fun `过期前 60 秒就该刷新`() {
        val session = sampleSession().copy(expiresAt = 10_000_000L)
        assertFalse("离过期还早，不该刷", session.needsRefresh(nowMs = 9_000_000L))
        assertTrue("进入 60 秒余量，该刷了", session.needsRefresh(nowMs = 9_950_000L))
        assertTrue("已过期，肯定该刷", session.needsRefresh(nowMs = 10_000_001L))
    }

    @Test
    fun `没有过期时间的会话不主动刷新`() {
        val session = sampleSession().copy(expiresAt = 0L)
        assertFalse(session.needsRefresh(nowMs = Long.MAX_VALUE / 2))
    }
}
