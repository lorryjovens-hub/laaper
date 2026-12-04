package com.wangzan101.mika.remote.laap

import com.wangzan101.mika.settings.KeyCipher
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 「连电脑上的 LAAP」的配置（Laaper 新增）。
 *
 * 只存两样东西：地址和令牌。令牌走 [KeyCipher] 加密——它等价于电脑上 LAAP 的全部权限，
 * 明文落在 App 私有目录里，等于把整台电脑的门钥匙放在抽屉里不锁。
 *
 * 默认**关闭且为空**：不配就不连，绝不偷偷往局域网里发请求。
 */
class LaapSettings(
    private val file: File,
    private val cipher: KeyCipher,
) {

    @Serializable
    data class Config(
        val url: String = "",
        val token: String = "",
        /** 开过一次之后记住；关掉就是彻底不连 */
        val enabled: Boolean = false,
    ) {
        val configured: Boolean get() = url.isNotBlank()
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _config = kotlinx.coroutines.flow.MutableStateFlow(read())
    val config: kotlinx.coroutines.flow.StateFlow<Config> = _config

    fun save(url: String, token: String, enabled: Boolean = true) {
        val clean = normalizeUrl(url)
        write(Config(clean, token.trim(), enabled))
        _config.value = Config(clean, token.trim(), enabled)
    }

    fun setEnabled(on: Boolean) {
        val c = _config.value
        write(c.copy(enabled = on))
        _config.value = c.copy(enabled = on)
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
            val bytes = cipher.encrypt(json.encodeToString(Config.serializer(), c).toByteArray(Charsets.UTF_8))
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    companion object {
        /**
         * 把用户随手输入的地址补成可用形式。
         *
         * 用户会输入 `192.168.1.5`、`192.168.1.5:8091`、`http://192.168.1.5:8091` 各种写法，
         * 全部当成一样的东西处理——**让格式问题消失在输入框里**，而不是在连接失败时让用户猜。
         */
        fun normalizeUrl(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
            // 去掉末尾的 / 和可能被粘进来的 /sse
            s = s.trimEnd('/')
            if (s.endsWith("/sse")) s = s.removeSuffix("/sse")
            // 没写端口时补 LAAP Hub 的默认端口——但**只给 IP / localhost 补**。
            // 域名不补：`https://laap.example.com` 该走 443，强行加 :8091 会连不上。
            val hostPart = s.substringAfter("://").substringBefore('/')
            if (!hostPart.contains(':')) {
                val isIp = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(hostPart) || hostPart == "localhost"
                if (isIp) s = "$s:8091"
            }
            return s
        }
    }
}
