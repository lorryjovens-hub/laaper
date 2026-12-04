package com.wangzan101.mika.account.payment

import android.content.Context
import com.wangzan101.mika.BuildConfig

/**
 * 支付服务地址的运行时配置。
 *
 * ## 为什么不能只靠 BuildConfig
 *
 * `BuildConfig.PAYMENT_BASE` 是**编译期常量**。写死它意味着：
 * 用户的电脑换了个 IP，就得重新打包一个 APK 给他 —— 荒唐。
 *
 * 真实情况是：这个地址会变（换 WiFi、路由器重分配、出差换网）。
 * 所以正确的分层是：
 *
 *   BuildConfig  →  出厂默认值（开发者本机，方便调试）
 *   SharedPreferences →  用户实际填的（优先，覆盖默认）
 *
 * 这里就是那一层"用户实际填的"。页面读它、写它，[PaymentApi] 用它。
 *
 * ## 为什么 token 也允许改
 *
 * 换了服务端就得换 token。让用户为改一个 token 重装 App 同样荒唐。
 * 但要注意：**token 不是密钥**。它只防未授权调用，防不了伪造订单 ——
 * 真正的防线是服务端的支付宝验签。所以存在明文 SharedPreferences 里
 * 是可以接受的；私钥绝对不能进客户端。
 */
class PaymentSettings(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("laaper_payment", Context.MODE_PRIVATE)

    /** 用户填的服务端地址；没填则用编译进包的默认值。 */
    var baseUrl: String
        get() = prefs.getString(KEY_BASE, null)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.PAYMENT_BASE
        set(value) {
            prefs.edit().putString(KEY_BASE, value.trim()).apply()
        }

    /** 下单用的 Bearer token；没填则用编译进包的默认值。 */
    var token: String
        get() = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.PAYMENT_TOKEN
        set(value) {
            prefs.edit().putString(KEY_TOKEN, value.trim()).apply()
        }

    /** 是否已经有可用地址（不管是默认的还是用户填的）。 */
    val isConfigured: Boolean get() = baseUrl.isNotBlank()

    /** 地址是否来自用户填写（而不是出厂默认）。界面上要能看出这个区别。 */
    val isCustom: Boolean get() = !prefs.getString(KEY_BASE, null).isNullOrBlank()

    fun reset() {
        prefs.edit().remove(KEY_BASE).remove(KEY_TOKEN).apply()
    }

    private companion object {
        const val KEY_BASE = "base_url"
        const val KEY_TOKEN = "api_token"
    }
}
