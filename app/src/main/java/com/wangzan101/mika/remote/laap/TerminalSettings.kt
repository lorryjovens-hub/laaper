package com.wangzan101.mika.remote.laap

import com.wangzan101.mika.settings.KeyCipher
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 「看电脑画面」的配置（Laaper 新增）。
 *
 * 和 [LaapSettings] 分开存，因为它们是**两个不同的东西、两把不同的钥匙**：
 *
 * - [LaapSettings] 连的是 8091（MCP Hub），令牌等于「能调哪些工具」。
 * - 这里的 terminal 连的是 8092（画面 + 输入注入），令牌等于「能看屏幕、能操作这台电脑」。
 *
 * 合成一个会出大问题：用户以为只是「连上看看」，实际把「能操作电脑」的权限
 * 也一起带上了。分开存，权限边界在文件层面就是清楚的。
 *
 * 令牌同样走 [KeyCipher] 加密——它比 8091 那把更敏感，因为那把还要靠工具才动得了，
 * 这把直接就是鼠标键盘。
 */
class TerminalSettings(
    private val file: File,
    private val cipher: KeyCipher,
) {

    @Serializable
    data class Config(
        /** 形如 http://192.168.10.22:8092 */
        val url: String = "",
        val token: String = "",
        val enabled: Boolean = false,
    ) {
        val configured: Boolean get() = url.isNotBlank() && token.isNotBlank()

        /** 拼出可直接加载的地址。令牌走 query，因为 WebView 首屏没法带 header。 */
        val webUrl: String
            get() = if (!configured) "" else
                "$url/?token=" + java.net.URLEncoder.encode(token, "UTF-8")

        /** 语音接口的基地址（原生请求用 header 带令牌，不拼 query）。 */
        val apiBase: String get() = url
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _config = kotlinx.coroutines.flow.MutableStateFlow(read())
    val config: kotlinx.coroutines.flow.StateFlow<Config> = _config

    fun save(url: String, token: String, enabled: Boolean = true) {
        val clean = normalize(url)
        write(Config(clean, token.trim(), enabled))
        _config.value = Config(clean, token.trim(), enabled)
    }

    fun clear() {
        runCatching { file.delete() }
        _config.value = Config()
    }

    private fun read(): Config {
        if (!file.exists()) return Config()
        return runCatching {
            val plain = String(cipher.decrypt(file.readBytes()), Charsets.UTF_8)
            json.decodeFromString<Config>(plain)
        }.getOrElse { Config() }
    }

    private fun write(c: Config) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeBytes(cipher.encrypt(json.encodeToString(Config.serializer(), c).toByteArray()))
        }
    }

    companion object {
        /**
         * 规整地址：补协议、补端口、去尾斜杠。
         *
         * 用户手输时什么形态都可能出现——`192.168.10.22`、`192.168.10.22:8092`、
         * `http://192.168.10.22:8092/`。都收敛成同一个规范形态，
         * 否则同一个地址会因为结尾多一个斜杠变成两条不同的配置。
         *
         * **协议不能一律补 http**：这个页面将来会被填两种地址——
         *   · LAAP Terminal 的 8092（纯 HTTP）
         *   · NexaDesk 的浏览器直连 47801（同端口先握手 TLS，明文一律 308 跳 HTTPS）
         * 补错协议的表现是“页面打不开”，而用户会以为是地址写错。
         * 所以按端口猜——猜错也只是换一个端口号的事。
         */
        fun normalize(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            val hadScheme = s.startsWith("http://") || s.startsWith("https://")
            if (!hadScheme) {
                s = if (_looksHttps(s)) "https://$s" else "http://$s"
            }
            s = s.trimEnd('/')
            val afterScheme = s.substringAfter("://")
            if (!afterScheme.contains(':')) s = "$s:8092"
            return s
        }

        /** 已知只走 TLS 的端口。没端口时按 8092 算（LAAP Terminal 的默认端口）。 */
        private fun _looksHttps(hostPort: String): Boolean {
            val port = hostPort.substringAfterLast(':', "")
            return port == "47801" || port == "443" || port == "8443"
        }
    }
}
