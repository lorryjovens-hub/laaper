package com.wangzan101.mika.account

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

/**
 * 订阅与付费模型（Laaper 新增）。
 *
 * 三档定价是 lorry 定的：月 **9 元**、年 **99 元**、买断 **299 元**。
 * 这个结构里有个必须写清楚的判断：**买断不是「更贵的一次性付费」，是「不再按月扣钱」的承诺**。
 * 所以它不该被摆成和月付并列的第三个按钮——那会让 299 看起来贵。
 * 界面上的排序与话术见 [PlanOffer.tagline]。
 *
 * 价格一律用**分**存整数。用浮点数存钱是初级错误，0.1+0.2 教过我们一次。
 */
enum class PlanTier {
    /** 未付费。功能不阉割，只是不能跨设备同步 */
    Free,

    /** 按月 */
    Monthly,

    /** 按年 */
    Yearly,

    /** 一次买断，长期有效 */
    Lifetime,
}

/**
 * 一档可购买方案。
 *
 * @param priceCents 价格（分）。月 900 = 9.00 元
 * @param months 覆盖月数；0 表示买断（不按月计）
 * @param badge 角标文案，没有就 null
 * @param tagline 一句话说清"这档适合谁"
 */
@Serializable
data class PlanOffer(
    val tier: PlanTier,
    @SerialName("price_cents") val priceCents: Int,
    val months: Int,
    val badge: String? = null,
    val tagline: String,
) {
    /** 格式化价格：9.00 → "9"，9900 → "99"。整数元不带小数，看着干净。 */
    val priceText: String
        get() = if (priceCents % 100 == 0) (priceCents / 100).toString()
        else "%.2f".format(priceCents / 100.0)

    /** 折算到每月多少钱，用于对比。买断不折算，返回 null。 */
    val monthlyEquivalentCents: Int?
        get() = if (months > 0) (priceCents.toDouble() / months).toInt() else null

    /** 相对月付节省百分比。用于「省 25%」这类角标，不夸大。 */
    fun savingVs(monthlyTotal: Int): Int? {
        if (monthlyTotal <= 0 || priceCents >= monthlyTotal) return null
        return ((monthlyTotal - priceCents) * 100.0 / monthlyTotal).toInt()
    }
}

/** 订阅状态。从服务端读，客户端只读不改——**权限判定永远在服务端**。 */
@Serializable
data class Subscription(
    @SerialName("tier") val tier: PlanTier = PlanTier.Free,
    /** 到期时间（毫秒）；买断为 null */
    @SerialName("expires_at") val expiresAt: Long? = null,
    /** 是否自动续费 */
    @SerialName("auto_renew") val autoRenew: Boolean = false,
) {
    /** 此刻是否仍然有效。买断永远有效；订阅看到期。 */
    fun isActive(nowMs: Long): Boolean = when (tier) {
        PlanTier.Free -> false
        PlanTier.Lifetime -> true
        else -> (expiresAt ?: 0L) > nowMs
    }

    /** 剩余天数；买断与未订阅返回 null。 */
    fun daysLeft(nowMs: Long): Long? =
        if (tier == PlanTier.Lifetime || expiresAt == null) null
        else ((expiresAt - nowMs) / 86_400_000L).coerceAtLeast(0)
}

/**
 * 定价表。**唯一的事实来源**。
 *
 * 为什么不在界面里写死三个卡片：价格是最容易改的东西，一旦散落在 UI 里，
 * 改价就得翻遍界面代码，而且总有一处会忘。这里定一次，界面只负责画。
 */
object Pricing {
    const val MONTHLY_CENTS = 900      // 9 元
    const val YEARLY_CENTS = 9_900     // 99 元
    const val LIFETIME_CENTS = 29_900  // 299 元

    val MONTHLY = PlanOffer(
        tier = PlanTier.Monthly,
        priceCents = MONTHLY_CENTS,
        months = 1,
        tagline = "先试一个月，随时可以停",
    )

    val YEARLY = PlanOffer(
        tier = PlanTier.Yearly,
        priceCents = YEARLY_CENTS,
        months = 12,
        badge = "最受欢迎",
        tagline = "一年 99 元，平均每月 8.25 元",
    )

    val LIFETIME = PlanOffer(
        tier = PlanTier.Lifetime,
        priceCents = LIFETIME_CENTS,
        months = 0,
        badge = "一次付清",
        tagline = "付一次，以后不再扣钱",
    )

    /** 界面展示顺序：**年付在中间**（视觉焦点位），买断放最后。 */
    val ALL = listOf(MONTHLY, YEARLY, LIFETIME)

    /** 年付相对按月付一年省多少。9×12=108，99 省 8%——如实写，不凑整不夸大。 */
    fun yearlySavingPercent(): Int = YEARLY.savingVs(MONTHLY_CENTS * 12) ?: 0

    /** 免费版能做什么。写进定价页，让用户知道不付钱也不是残废。 */
    val FREE_FEATURES = listOf(
        "手机操作、网页浏览、Linux 沙箱",
        "本地记忆与技能，全部留在本机",
        "不限次数的任务执行",
    )

    /** 付费买的是什么。**只有这几条**——不把本地功能锁进付费墙。 */
    val PAID_FEATURES = listOf(
        "跨设备同步记忆与对话",
        "云端加密备份（换机不丢）",
        "多设备同时在线",
        "优先模型通道",
    )
}
