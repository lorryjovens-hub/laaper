package com.wangzan101.mika.remote.laap

import com.wangzan101.mika.voice.Tts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「连电脑」的地址归一化 + 朗读前的文本清理。
 *
 * 这两块都是纯函数，但都是**用户第一眼就会遇到的问题**：
 * 地址少写端口 = 连不上；念出「三个反引号」= 这东西坏了。
 * 所以它们值得被钉住。
 */
class LaapConnectionTest {

    @Test
    fun `地址归一化：各种写法都收敛到同一个结果`() {
        val expect = "http://192.168.1.5:8091"
        assertEquals(expect, LaapSettings.normalizeUrl("192.168.1.5"))
        assertEquals(expect, LaapSettings.normalizeUrl("192.168.1.5:8091"))
        assertEquals(expect, LaapSettings.normalizeUrl("http://192.168.1.5:8091"))
        assertEquals(expect, LaapSettings.normalizeUrl("http://192.168.1.5:8091/"))
        // 用户把 /sse 也粘进来很常见，补路径是我们的事
        assertEquals(expect, LaapSettings.normalizeUrl("http://192.168.1.5:8091/sse"))
        assertEquals(expect, LaapSettings.normalizeUrl("  192.168.1.5  "))
    }

    @Test
    fun `地址归一化：保留自定义端口与 https`() {
        assertEquals("http://10.0.0.8:9000", LaapSettings.normalizeUrl("10.0.0.8:9000"))
        assertEquals("https://laap.example.com", LaapSettings.normalizeUrl("https://laap.example.com"))
    }

    @Test
    fun `地址归一化：空输入就是空，不编造地址`() {
        assertEquals("", LaapSettings.normalizeUrl(""))
        assertEquals("", LaapSettings.normalizeUrl("   "))
    }

    @Test
    fun `拼 SSE 路径不会出现双斜杠`() {
        assertEquals("http://h:1/sse", LaapClient.joinUrl("http://h:1", "/sse"))
        assertEquals("http://h:1/sse", LaapClient.joinUrl("http://h:1/", "/sse"))
        assertEquals("http://h:1/sse", LaapClient.joinUrl("http://h:1", "sse"))
    }

    @Test
    fun `朗读前清掉 Markdown 标记，只念人话`() {
        val md = """
            ## 标题

            这是**重点**，还有 `行内代码`。

            ```kotlin
            val x = 1
            ```
            详情见 [文档](https://example.com/a)。
        """.trimIndent()

        val spoken = Tts.clean(md)

        assertTrue("不该念出代码块内容", !spoken.contains("val x = 1"))
        assertTrue("代码块应有替代语", spoken.contains("代码略"))
        assertTrue("不该念出星号", !spoken.contains("**"))
        assertTrue("不该念出反引号", !spoken.contains("`"))
        assertTrue("不该念出 URL", !spoken.contains("https://"))
        assertTrue("链接文字要保留", spoken.contains("文档"))
    }

    @Test
    fun `朗读前把多余空白压成单空格`() {
        assertEquals("甲 乙 丙", Tts.clean("甲   乙\n\n\n丙"))
    }

    @Test
    fun `纯空白不会被念出来`() {
        assertEquals("", Tts.clean("   \n\t  "))
    }
}
