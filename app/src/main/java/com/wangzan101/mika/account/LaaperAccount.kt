package com.wangzan101.mika.account

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Laaper 账号模型（本文件是 Laaper 新增，上游 Mika 没有账号系统）。
 *
 * 设计前提，改动前请先读 [docs/laaper-account-multitenant.md]：
 *
 * 1. **未登录也能用全部功能。** 上游 Mika 最值钱的承诺是「没有服务器、数据只在手机」。
 *    账号是可选增强，不是登录墙——所以 [AccountState] 的第一等公民是 [Local]。
 * 2. **一个账号 = 一个 LAAPer 身份**，编号沿用 LAAP 内部制（`LAAP-AGENT-00042`）。
 *    编号由服务端在注册时签发，客户端只读，不可自造、不可改。
 * 3. **匿名也是账号。** 匿名用户同样有 uid，据此隔离数据；将来他愿不愿意绑定邮箱/手机号，
 *    数据都原样继承。这条能救回大量流失。
 */

/** 服务端签发的 LAAPer 身份。字段与 `laaper.identities` 表一一对应。 */
@Serializable
data class LaaperIdentity(
    /** auth.users.id，也是所有数据行的 owner_id */
    @SerialName("id") val userId: String,
    /** `LAAP-AGENT-00042`，服务端签发 */
    @SerialName("laaper_no") val laaperNo: String,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    /** 自我连续性锚点摘要（明文，用于跨设备对齐"我是谁"） */
    @SerialName("identity_root") val identityRoot: String? = null,
)

/**
 * 一次登录会话。**只存在于内存与本地加密文件**，不上传任何地方。
 *
 * [refreshToken] 与 [accessToken] 都是敏感凭据，落盘时必须经 [AccountStore] 的加密。
 */
@Serializable
data class AccountSession(
    val identity: LaaperIdentity,
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String? = null,
    /** 绝对时间戳（毫秒）。到点前要刷新，不要等请求失败了再刷。 */
    @SerialName("expires_at") val expiresAt: Long = 0L,
    /** 匿名账号：有 uid、能隔离数据，但还没绑定任何凭据 */
    @SerialName("is_anonymous") val isAnonymous: Boolean = true,
    /** 签发这次会话的设备标识，用于同步游标与冲突裁决 */
    @SerialName("device_id") val deviceId: String? = null,
) {
    /** 距过期不足 [SESSION_SKEW_MS] 就该刷新了——留余量，避免"刚好在路上"过期。 */
    fun needsRefresh(nowMs: Long): Boolean = expiresAt > 0 && nowMs >= expiresAt - SESSION_SKEW_MS
}

/**
 * 刷新提前量。
 *
 * 刻意放在文件级而不是 data class 的 companion 里：kotlinx.serialization 生成的 `serializer()`
 * 就在 companion 上，自己声明一个 private companion 会把它遮住（编译报
 * "Cannot access 'companion object Companion': it is private"）。
 */
private const val SESSION_SKEW_MS = 60_000L

/**
 * 账号状态机。
 *
 * 刻意只有两种状态：**要么本地模式，要么已登录**。
 * 不设"登录中/同步中"这类中间态——那些是实现细节，不该让调用方分支处理。
 */
sealed interface AccountState {

    /**
     * 本地模式：和上游 Mika 完全一样，数据只在手机，SQLCipher 加密。
     * **功能不阉割**，这是产品红线。
     */
    data object Local : AccountState

    /**
     * 已登录。[session] 里可能仍是匿名身份（[AccountSession.isAnonymous]），
     * 那意味着：数据已经开始按 uid 隔离，但还没绑定凭据、还不能跨设备。
     */
    data class SignedIn(val session: AccountSession) : AccountState {
        val identity: LaaperIdentity get() = session.identity
        val isAnonymous: Boolean get() = session.isAnonymous

        /** 能否跨设备同步。匿名账号不能——没有凭据就无法在新设备上证明"我是我"。 */
        val canSync: Boolean get() = !session.isAnonymous
    }
}

/** 数据会去哪里。首页与设置页都要如实显示这个，不能藏。 */
enum class DataDestination {
    /** 只在本机，加密存储 */
    DeviceOnly,

    /** 本机为主副本 + 云端密文备份（服务端读不到明文） */
    DeviceAndCloudEncrypted,
}
