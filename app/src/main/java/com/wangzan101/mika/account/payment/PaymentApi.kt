package com.wangzan101.mika.account.payment

import com.wangzan101.mika.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 支付服务端客户端。
 *
 * ## 为什么不直接在 App 里签名
 *
 * 支付宝 App 支付要求用**应用私钥**对订单参数签名，再把签名字符串交给收银台 SDK。
 * 私钥一旦进了 APK，任何人反编译就能用你的账户收款 —— 这不是"风险"，是必然。
 *
 * 所以分工是死的：
 *   - 服务端持私钥、生成 `orderStr`（[PaymentApi.createOrder]）
 *   - 客户端只负责把 `orderStr` 交给支付宝 SDK 调起收银台（[AlipayLauncher]）
 *
 * 客户端从头到尾看不到私钥，也看不到任何能伪造订单的东西。
 *
 * ## 为什么 9000 不算付款成功
 *
 * 支付宝 SDK 返回 `resultStatus=9000` 只说明**收银台那一步走完了**。
 * 用户在别的设备上撤单、支付宝风控冻结、或者干脆是伪造的回调，都能让客户端
 * 以为成功而钱没到账。判断付款成功只有一个可靠来源：
 *
 *   **服务端**（它收到验签通过的异步通知，或主动查单确认）
 *
 * 所以 [PaymentApi.queryOrder] 才是结论，`resultStatus` 只是"该去问服务端了"的信号。
 */
class PaymentApi(
    private val baseUrl: String = BuildConfig.PAYMENT_BASE,
    private val token: String = BuildConfig.PAYMENT_TOKEN,
    client: OkHttpClient? = null,
) {
    /**
     * 用运行时设置构造。App 里应该用这个构造函数，而不是默认的 BuildConfig 版本 ——
     * 因为用户可能改了地址（换 WiFi、换电脑），改完不用重装。
     */
    constructor(settings: PaymentSettings, client: OkHttpClient? = null) : this(
        baseUrl = settings.baseUrl,
        token = settings.token,
        client = client,
    )
    private val http = client ?: OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** 是否已配置服务端地址。没配时界面应提示而不是假装能付款。 */
    val isConfigured: Boolean get() = baseUrl.isNotBlank()

    /**
     * 下单，拿 `orderStr`。
     *
     * `userId` 传当前账号的 Supabase user id。**它决定钱到账后权益发给谁**：
     * 不带 userId 也能付，但服务端不知道给谁开会员（会在日志里留痕并跳过）。
     */
    suspend fun createOrder(productId: String, userId: String?): PaymentOrder = withContext(Dispatchers.IO) {
        if (!isConfigured) throw PaymentException.NotConfigured()
        val body = buildJsonObject {
            put("productId", productId)
            userId?.takeIf { it.isNotBlank() }?.let { put("userId", it) }
        }
        val resp = post("/api/pay/create", body.toString())
        json.decodeFromString<PaymentOrder>(resp)
    }

    /** 查订单状态。**这是付款成功的唯一依据。** */
    suspend fun queryOrder(outTradeNo: String): OrderStatus = withContext(Dispatchers.IO) {
        if (!isConfigured) throw PaymentException.NotConfigured()
        val resp = post("/api/pay/query", buildJsonObject { put("outTradeNo", outTradeNo) }.toString())
        json.decodeFromString<OrderStatusEnvelope>(resp).let {
            OrderStatus(
                outTradeNo = it.outTradeNo ?: outTradeNo,
                status = it.status ?: "UNKNOWN",
                paid = it.status in PAID_STATES,
                amount = it.totalAmount,
            )
        }
    }

    /**
     * 轮询直到订单确定（或超时）。
     *
     * 为什么需要轮询而不是查一次：支付宝的异步通知到服务端有秒级延迟，
     * 客户端在收银台返回后立刻查，可能还是 CREATED。盲目失败会让用户
     * 以为没付成功而重复付款 —— 那是资损。
     */
    suspend fun waitForSettlement(
        outTradeNo: String,
        timeoutMs: Long = 20_000,
        intervalMs: Long = 1_200,
    ): OrderStatus {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = OrderStatus(outTradeNo, "UNKNOWN", false, null)
        while (System.currentTimeMillis() < deadline) {
            last = try {
                queryOrder(outTradeNo)
            } catch (e: PaymentException) {
                throw e
            } catch (_: Exception) {
                last // 网络抖动就再试，不算失败
            }
            if (last.paid || last.status in TERMINAL_NON_PAID) return last
            kotlinx.coroutines.delay(intervalMs)
        }
        return last
    }

    private fun post(path: String, body: String): String {
        val builder = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .post(body.toRequestBody("application/json".toMediaType()))
        if (token.isNotBlank()) builder.header("Authorization", "Bearer $token")
        http.newCall(builder.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                throw when (r.code) {
                    401, 403 -> PaymentException.Unauthorized()
                    400 -> PaymentException.BadRequest(text.take(200))
                    else -> PaymentException.Server(r.code, text.take(200))
                }
            }
            return text
        }
    }

    private companion object {
        /** 服务端认定已付款的状态 */
        val PAID_STATES = setOf("PAID", "REFUNDED", "PARTIAL_REFUND")

        /** 终态且未付款：不必再等 */
        val TERMINAL_NON_PAID = setOf("CLOSED", "FAILED")
    }
}

/** 服务端返回的下单结果 */
@Serializable
data class PaymentOrder(
    val outTradeNo: String,
    val orderStr: String,
    val amount: String,
    val subject: String,
)

/** 查单结果（客户端视角） */
data class OrderStatus(
    val outTradeNo: String,
    val status: String,
    /** 服务端确认收到钱 */
    val paid: Boolean,
    val amount: String?,
)

@Serializable
private data class OrderStatusEnvelope(
    @SerialName("out_trade_no") val outTradeNo: String? = null,
    val status: String? = null,
    @SerialName("total_amount") val totalAmount: String? = null,
)

sealed class PaymentException(message: String) : Exception(message) {
    /** 没配支付服务地址 */
    class NotConfigured : PaymentException("支付服务未配置")

    /** token 不对或被拒 */
    class Unauthorized : PaymentException("支付服务拒绝了这次请求")

    /** 参数问题（商品 id 不对等） */
    class BadRequest(detail: String) : PaymentException("请求参数有误：$detail")

    /** 服务端异常 */
    class Server(private val statusCode: Int, detail: String) :
        PaymentException("支付服务异常($statusCode)：$detail") {
        fun code(): Int = statusCode
    }
}
