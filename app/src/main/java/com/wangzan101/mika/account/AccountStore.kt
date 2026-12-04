package com.wangzan101.mika.account

import android.content.Context
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 会话存储的抽象。
 *
 * 存在这份接口只有一个理由：**让业务层能在没有 Android 设备的地方被测试**。
 * [AccountStore] 依赖 Android Keystore，JVM 单测跑不了；但“刷新失败该不该登出”
 * 这类判断恰恰是最需要测的——它错了会让人以为账号丢了。
 */
interface SessionStore {
    fun load(): AccountSession?
    fun save(session: AccountSession)
    fun clear()
}

/**
 * 会话的本地加密存储（Laaper 新增）。
 *
 * 三个刻意的选择：
 *
 * 1. **密钥用 Android Keystore，文件用它的 AES 密钥包起来**（复用 [KeyCipher]，与 API Key 同一套设施）。
 *    密钥不出系统保护区，卸载即失效；即使 App 私有目录被完整拷走，没有那台设备的 Keystore 也解不开。
 * 2. **写文件走 tmp + rename**。断电或被杀进程时，宁可留着旧会话，也不要留半个文件——半个文件等于登出，
 *    而"莫名其妙被登出"会让人怀疑账号丢了。
 * 3. **读失败一律当未登录**，且**不删坏文件**。坏文件是排查线索，删掉就再也查不出为什么登出。
 */
class AccountStore(
    private val file: File,
    private val cipher: KeyCipher,
    private val json: Json = Json {
        ignoreUnknownKeys = true      // 服务端加字段不该让我们解不开
        encodeDefaults = true
        explicitNulls = false
    },
) : SessionStore {

    /** 读出会话；没有、解不开、格式不对，一律返回 null。 */
    override fun load(): AccountSession? {
        if (!file.exists()) return null
        return runCatching {
            val plain = cipher.decrypt(file.readBytes())
            json.decodeFromString<AccountSession>(plain.toString(Charsets.UTF_8))
        }.getOrNull()
    }

    /** 写入会话。失败抛出——登不进去必须让人知道，不能假装成功。 */
    override fun save(session: AccountSession) {
        val bytes = cipher.encrypt(json.encodeToString(AccountSession.serializer(), session).toByteArray())
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            // rename 在少数文件系统上会失败，退回直接覆盖
            file.writeBytes(bytes)
            tmp.delete()
        }
    }

    /** 登出：删掉会话文件与临时文件。 */
    override fun clear() {
        runCatching { file.delete() }
        runCatching { File(file.path + ".tmp").delete() }
    }

    companion object {
        /** App 私有目录下的会话文件（已加密）。 */
        fun defaultFile(context: Context): File =
            File(File(context.filesDir, "laaper-account"), "session.bin")

        /**
         * 生产用实例：Keystore 密钥别名带 laaper 前缀。
         * 刻意不复用上游的 `mika-provider-keys`，避免两类凭据共用一个密钥（密钥分离是基本纪律）。
         */
        fun create(context: Context): AccountStore =
            AccountStore(defaultFile(context), KeystoreKeyCipher("laaper-account-keys"))
    }
}
