package com.wangzan101.mika.account.payment

import android.app.Activity
import com.alipay.sdk.app.PayTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 支付宝收银台调起。
 *
 * 这一层只做一件事：把服务端给的 `orderStr` 交给支付宝 SDK，再把**原始结果**带回来。
 * 它**不做任何"成功"判断** —— 见下面的说明。
 *
 * ## resultStatus 的含义（来自支付宝文档，这里只列我们关心的）
 *
 * | 值 | 含义 |
 * |---|---|
 * | 9000 | 收银台流程走完 |
 * | 6001 | 用户中途取消 |
 * | 4000 | 订单支付失败 |
 * | 5000 | 重复请求（该订单已处理过） |
 * | 6002 | 网络连接出错 |
 * | 8000 | 正在处理中（结果未知） |
 *
 * ## 为什么 9000 不等于到账
 *
 * "收银台流程走完"和"钱到了商户账上"是两件事：
 *
 * - 用户可能在支付宝 App 里点了付款，但因为余额不足、风控拦截而实际未扣款
 * - 客户端可能被篡改，伪造一个 9000 出来
 * - 网络中断时 SDK 可能误报
 *
 * 所以 9000 的作用只有一个：**告诉客户端"现在该去问服务端了"**。
 * 真正的结论来自 [PaymentApi.waitForSettlement]。
 *
 * 尤其 6001（用户取消）也**不能**据此断定没付款 —— 有用户取消后又从支付宝
 * 账单里继续付的情况。所以取消时同样要查一次服务端，只是不用等太久。
 */
object AlipayLauncher {

    /** 一次调起的原始结果。 */
    data class RawResult(
        val resultStatus: String,
        /** 支付宝返回的业务结果原文（含签名，客户端不解析、不信任） */
        val result: String,
        val memo: String,
    ) {
        /** 收银台流程走完了。**不代表钱到账**。 */
        val clientThinksPaid: Boolean get() = resultStatus == "9000"

        /** 用户主动取消 */
        val cancelled: Boolean get() = resultStatus == "6001"

        /** 说明给用户看的一句话 */
        fun describe(): String = when (resultStatus) {
            "9000" -> "正在确认支付结果…"
            "6001" -> "已取消支付"
            "4000" -> "支付失败"
            "5000" -> "该订单已处理过"
            "6002" -> "网络异常，稍后可在「我的订单」查看"
            "8000" -> "支付结果处理中，稍后会自动确认"
            else -> "支付未完成（$resultStatus）"
        }
    }

    /**
     * 调起收银台。**必须在主线程外调用**（PayTask.payV2 是阻塞的）。
     *
     * @param orderStr 服务端 `POST /api/pay/create` 返回的签名字符串
     */
    suspend fun pay(activity: Activity, orderStr: String): RawResult = withContext(Dispatchers.IO) {
        // 第二个参数 true = 由 SDK 负责唤起支付宝客户端；
        // 没装支付宝时会走 H5 收银台。两者体验不同但结果口径一致。
        val map: Map<String, String> = PayTask(activity).payV2(orderStr, true)
        RawResult(
            resultStatus = map["resultStatus"].orEmpty(),
            result = map["result"].orEmpty(),
            memo = map["memo"].orEmpty(),
        )
    }
}
