package com.wangzan101.mika.ui.auth

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import com.wangzan101.mika.account.payment.AlipayLauncher
import com.wangzan101.mika.account.payment.PaymentApi
import com.wangzan101.mika.account.payment.PaymentException
import com.wangzan101.mika.account.payment.PaymentSettings
import kotlinx.coroutines.launch
import com.wangzan101.mika.account.PlanOffer
import com.wangzan101.mika.account.PlanTier
import com.wangzan101.mika.account.Pricing
import com.wangzan101.mika.account.Subscription
import com.wangzan101.mika.ui.theme.MikaTheme

/**
 * 订阅页（Laaper 新增）。
 *
 * 三条产品判断写在这里，改界面之前先读：
 *
 * 1. **先说不付钱能干什么。** 上游 Mika 的全部能力在免费版里一个不少，
 *    付费买的只有「跨设备」这一件事。定价页如果只列付费功能，用户会以为
 *    免费版是试用装——那是欺骗，而且装完发现想用的都能用，反而觉得被耍。
 *
 * 2. **年付放中间。** 三档横排时中间位是视觉落点，所以把最想卖的那档放那儿，
 *    并给「最受欢迎」角标。默认选中也是它——默认值就是产品意见。
 *
 * 3. **买断不折算到月。** 299 除不了月，一算就变成「每月 2.5 元用十年」这种
 *    夸张话术。它的话术是「付一次，以后不再扣钱」——卖的是"不用再想这件事"。
 *
 * 支付通道接通后，按钮直连服务端下单 → 调起支付宝收银台 → 服务端确认到账。
 *
 * 一条必须守住的规矩：**收银台返回成功不等于钱到账**。
 * 所以按钮点下去后会经历「下单 → 收银台 → 确认中」三步，最后一步问的是
 * 服务端，不是支付宝 SDK。详见 [PaymentApi]。
 */
@Composable
fun SubscriptionScreen(
    current: Subscription,
    onBack: () -> Unit,
    onSelect: (PlanTier) -> Unit,
    /** 当前登录账号的 user id；为空则钱能付但权益无处可发 */
    userId: String? = null,
    /** 支付服务，测试时可注入替身；不传则按运行时设置构造 */
    paymentApi: PaymentApi? = null,
) {
        MikaTheme(dark = true) {
    val c = MikaTheme.colors
    var selected by remember { mutableStateOf(PlanTier.Yearly) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // 地址从设置读，不是写死的 BuildConfig —— 用户换网/换电脑不用重装
    val api = paymentApi ?: remember { PaymentApi(PaymentSettings(context)) }
    var payState by remember { mutableStateOf<PayUiState>(PayUiState.Idle) }

    // 支付进行中不允许重复点：重复下单会生成两笔订单，用户可能付两次
    val busy = payState is PayUiState.Working
    val payConfigured = api.isConfigured

    fun startPay(tier: PlanTier) {
        if (busy) return
        val activity = context.findActivity()
        if (activity == null) {
            payState = PayUiState.Failed("无法找到窗口，请退出重进")
            return
        }
        val productId = when (tier) {
            PlanTier.Monthly -> "month"
            PlanTier.Yearly -> "year"
            PlanTier.Lifetime -> "lifetime"
            PlanTier.Free -> return
        }
        scope.launch {
            var createdOrderNo: String? = null
            try {
                payState = PayUiState.Working("正在创建订单…")
                val order = api.createOrder(productId, userId)
                createdOrderNo = order.outTradeNo

                payState = PayUiState.Working("正在打开支付宝…")
                val raw = AlipayLauncher.pay(activity, order.orderStr)

                // 用户取消：仍然查一次 —— 有人会在取消后从支付宝账单里继续付
                if (raw.cancelled) {
                    val st = runCatching { api.queryOrder(order.outTradeNo) }.getOrNull()
                    payState = if (st?.paid == true) PayUiState.Succeeded(st.amount)
                    else PayUiState.Cancelled
                    return@launch
                }

                // 不管 SDK 说什么，结论都问服务端
                payState = PayUiState.Working("正在确认支付结果…")
                val settled = api.waitForSettlement(order.outTradeNo)
                payState = if (settled.paid) {
                    PayUiState.Succeeded(settled.amount ?: order.amount)
                } else when (settled.status) {
                    // 服务端明确说单子关了 / 失败 → 这才叫失败
                    "CLOSED", "FAILED" -> PayUiState.Failed(
                        "订单已关闭，没有扣款。可以重新购买。"
                    )
                    // 其余都是“还不知道”，不是“失败”
                    else -> PayUiState.Unconfirmed(
                        outTradeNo = order.outTradeNo,
                        reason = "服务器还在等通道确认",
                    )
                }
            } catch (e: PaymentException.NotConfigured) {
                payState = PayUiState.Failed("支付服务未配置，请联系开发者")
            } catch (e: PaymentException.Unauthorized) {
                payState = PayUiState.Failed("支付服务拒绝了请求（授权配置有误）")
            } catch (e: PaymentException.BadRequest) {
                // 参数问题是我们自己的错，可以重试（且重试前会重新校验）
                payState = PayUiState.Failed("下单参数有误，请重试")
            } catch (e: PaymentException.Server) {
                // 服务端 5xx：**订单可能已经建了、钱可能已经付了**。
                // 绝不能显示“支付失败”。
                payState = PayUiState.Unconfirmed(
                    outTradeNo = createdOrderNo ?: "（未拿到）",
                    reason = "服务器返回异常（${e.code()}）",
                )
            } catch (e: Exception) {
                // 网络中断、解析失败、超时 —— 同样不知道钱到底付没付
                payState = if (createdOrderNo != null) {
                    PayUiState.Unconfirmed(
                        outTradeNo = createdOrderNo,
                        reason = "网络或连接异常",
                    )
                } else {
                    // 连订单都没建出来，那时候用户肯定没付，可以算失败
                    PayUiState.Failed("无法连接支付服务，请检查网络后重试")
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0xFF050506))) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            Text(
                "‹  返回",
                color = c.ink3,
                fontSize = 14.sp,
                modifier = Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onBack() },
            )

            Spacer(Modifier.height(36.dp))
            Text(
                "不付钱，也什么都能用",
                color = c.ink,
                fontSize = 30.sp,
                lineHeight = 40.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "手机操作、本地记忆、技能、沙箱——免费版一个不少。\n付费只买一件事：让你的记忆跟着你走。",
                color = c.ink3,
                fontSize = 14.sp,
                lineHeight = 22.sp,
            )

            Spacer(Modifier.height(28.dp))

            // 免费版说明：用一行字，不占一张卡的位置
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dot(Color(0xFF4BB37C))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (current.tier == PlanTier.Free) "当前：本地版（功能完整）" else "本地功能始终完整",
                    color = c.ink2,
                    fontSize = 13.sp,
                )
            }

            Spacer(Modifier.height(24.dp))

            // 三档卡片，纵向排列（手机上横排会把价格挤到看不清）
            Pricing.ALL.forEach { offer ->
                PlanCard(
                    offer = offer,
                    selected = selected == offer.tier,
                    onSelect = { selected = offer.tier },
                )
                Spacer(Modifier.height(12.dp))
            }

            Spacer(Modifier.height(20.dp))

            Text("订阅后你能得到", color = c.ink3, fontSize = 12.sp, letterSpacing = 1.sp)
            Spacer(Modifier.height(12.dp))
            Pricing.PAID_FEATURES.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 5.dp)) {
                    Tick()
                    Spacer(Modifier.width(10.dp))
                    Text(f, color = c.ink2, fontSize = 14.sp)
                }
            }

            Spacer(Modifier.height(24.dp))
            // 结果未知时，按钮不能是“再买一次”—— 那会生成第二笔订单，
            // 用户可能付两次。改成“重新查询”，只查单不下单。
            val unconfirmed = payState as? PayUiState.Unconfirmed
            SubscribeButton(
                text = when {
                    busy -> (payState as PayUiState.Working).label
                    payState is PayUiState.Succeeded -> "已开通"
                    unconfirmed != null -> "重新查询支付结果"
                    !payConfigured -> "支付服务未配置"
                    else -> when (selected) {
                        PlanTier.Monthly -> "订阅 · 9 元/月"
                        PlanTier.Yearly -> "订阅 · 99 元/年"
                        PlanTier.Lifetime -> "买断 · 299 元"
                        PlanTier.Free -> "选择一档"
                    }
                },
                enabled = !busy && payState !is PayUiState.Succeeded && payConfigured,
                onClick = {
                    if (unconfirmed != null) {
                        // 只重新查，不新建订单
                        scope.launch {
                            payState = PayUiState.Working("正在查询…")
                            payState = try {
                                val settled = api.waitForSettlement(unconfirmed.outTradeNo, timeoutMs = 8_000)
                                if (settled.paid) PayUiState.Succeeded(settled.amount)
                                else PayUiState.Unconfirmed(unconfirmed.outTradeNo, "通道还没确认")
                            } catch (e: Exception) {
                                PayUiState.Unconfirmed(unconfirmed.outTradeNo, "查询失败，稍后再试")
                            }
                        }
                    } else {
                        onSelect(selected)
                        startPay(selected)
                    }
                },
            )

            // 结果提示：成功、失败、未知、取消 —— 各说各的，不混成一句“操作完成”。
            //
            // 特别是 Unconfirmed 和 Failed 必须分开说：
            // “未知”用警告色（黄），措辞里必须带“请勿重复支付”；
            // “失败”才能用错误色（红）。把两者搞混会让人重复付款。
            val notice = when (val s = payState) {
                is PayUiState.Succeeded ->
                    "已开通 · 实付 ${s.amount ?: ""} 元。权益稍后同步到账号。"
                is PayUiState.Failed -> s.message
                is PayUiState.Unconfirmed ->
                    "尚未确认支付结果（${s.reason}）。\n" +
                        "如果已在支付宝完成付款，请勿重复支付，几分钟后会自动到账。\n" +
                        "订单号：${s.outTradeNo}"
                PayUiState.Cancelled -> "已取消支付"
                else -> null
            }
            if (notice != null) {
                Spacer(Modifier.height(14.dp))
                val tone = when (payState) {
                    is PayUiState.Succeeded -> Color(0xFF7FD8A6)
                    is PayUiState.Failed -> Color(0xFFE8A0A0)
                    is PayUiState.Unconfirmed -> Color(0xFFE8C87A) // 警告色，不是错误色
                    else -> c.ink3
                }
                Text(
                    notice,
                    color = tone,
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(14.dp))
            Text(
                when {
                    !payConfigured -> "支付服务地址还没配置。开通后按钮即可付款。"
                    userId == null -> "未登录时也能付款，但权益无法绑定到账号——建议先开启账号。"
                    else -> "支付由支付宝处理，我们不接触你的支付信息。"
                },
                color = c.ink3.copy(alpha = 0.75f),
                fontSize = 11.5.sp,
                lineHeight = 17.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "订阅可随时在系统「订阅管理」中取消；已购买期限内权益不变。",
                color = c.ink3.copy(alpha = 0.6f),
                fontSize = 11.sp,
                lineHeight = 16.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(28.dp))
        }
    }

        }}

/**
 * 一档方案卡。
 *
 * 选中态靠三样东西同时变化：描边变亮、缩放 1.02、角标亮起。
 * 单靠描边在暗色背景下不够明显——很多人看不出 1px 的灰度差。
 */
@Composable
private fun PlanCard(offer: PlanOffer, selected: Boolean, onSelect: () -> Unit) {
    val c = MikaTheme.colors
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.015f else 1f,
        animationSpec = spring(dampingRatio = 25f / 10f, stiffness = 500f),
        label = "plan-scale",
    )

    Column(
        Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Color(0xFF141416) else Color(0xFF0C0C0E))
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) Color.White.copy(alpha = 0.34f) else c.edge.copy(alpha = 0.7f),
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onSelect,
            )
            .padding(18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tierName(offer.tier), color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            offer.badge?.let {
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = if (selected) 0.14f else 0.06f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(it, color = if (selected) c.ink else c.ink3, fontSize = 10.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            RadioDot(selected)
        }

        Spacer(Modifier.height(14.dp))

        Row(verticalAlignment = Alignment.Bottom) {
            Text("¥", color = c.ink2, fontSize = 16.sp, modifier = Modifier.padding(bottom = 5.dp))
            Text(
                offer.priceText,
                color = c.ink,
                fontSize = 40.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 42.sp,
            )
            Text(
                when (offer.tier) {
                    PlanTier.Monthly -> " / 月"
                    PlanTier.Yearly -> " / 年"
                    PlanTier.Lifetime -> " 一次付清"
                    PlanTier.Free -> ""
                },
                color = c.ink3,
                fontSize = 13.sp,
                modifier = Modifier.padding(bottom = 7.dp, start = 4.dp),
            )
        }

        Spacer(Modifier.height(8.dp))
        Text(offer.tagline, color = c.ink3, fontSize = 12.5.sp, lineHeight = 18.sp)

        // 年付标出相对月付的节省，但只说真话：9×12=108，99 省 8%
        if (offer.tier == PlanTier.Yearly) {
            Spacer(Modifier.height(8.dp))
            Text(
                "相比按月付一年省 ${Pricing.yearlySavingPercent()}%",
                color = Color(0xFF4BB37C),
                fontSize = 11.5.sp,
            )
        }
    }
}

@Composable
private fun RadioDot(selected: Boolean) {
    val c = MikaTheme.colors
    Box(
        Modifier
            .size(18.dp)
            .clip(RoundedCornerShape(999.dp))
            .border(
                1.5.dp,
                if (selected) Color.White.copy(alpha = 0.8f) else c.edge,
                RoundedCornerShape(999.dp),
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(999.dp)).background(Color.White))
        }
    }
}

@Composable
private fun Dot(color: Color) {
    Box(Modifier.size(6.dp).clip(RoundedCornerShape(999.dp)).background(color))
}

@Composable
private fun Tick() {
    Box(
        Modifier.size(16.dp).clip(RoundedCornerShape(999.dp)).background(Color.White.copy(alpha = 0.08f)),
        contentAlignment = Alignment.Center,
    ) {
        Text("✓", color = Color(0xFF4BB37C), fontSize = 10.sp, fontWeight = FontWeight.Bold)
    }
}

/** 订阅按钮：反白，按下轻微回弹。与登录页主按钮同一套手感。 */
@Composable
private fun SubscribeButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.975f else 1f,
        animationSpec = spring(dampingRatio = 25f / 10f, stiffness = 500f),
        label = "sub-scale",
    )
    // 不可用时不用系统灰底：那会让「未配置」和「已开通」看起来一模一样。
    // 降不透明度、保留形状，用户能看出「它在，但现在点不了」。
    val bg = if (enabled) Color(0xFFEDEDED) else Color(0xFF2A2A2D)
    val fg = if (enabled) Color(0xFF0A0A0B) else Color(0xFF8A8A90)
    Box(
        Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .then(
                if (enabled) {
                    Modifier.clickable(interactionSource = source, indication = null, onClick = onClick)
                } else Modifier
            )
            .padding(vertical = 17.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = fg, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 支付流程的状态。 */
private sealed interface PayUiState {
    data object Idle : PayUiState
    data class Working(val label: String) : PayUiState
    data class Succeeded(val amount: String?) : PayUiState

    /** 确定没成功，且可以安全重试。 */
    data class Failed(val message: String) : PayUiState

    /**
     * 结果未知 —— 可能已经付了，只是我们查不到。
     *
     * 必须和 [Failed] 分开。如果把“查不到”当成“失败”展示，
     * 用户会再付一次，造成重复扣款。这是真会花钱的错误。
     */
    data class Unconfirmed(val outTradeNo: String, val reason: String) : PayUiState

    data object Cancelled : PayUiState
}

/** Compose 里拿 Activity：ContextWrapper 可能包了好几层，得一层层剥。 */
private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return ctx as? Activity
}

private fun tierName(t: PlanTier): String = when (t) {
    PlanTier.Free -> "本地版"
    PlanTier.Monthly -> "按月"
    PlanTier.Yearly -> "按年"
    PlanTier.Lifetime -> "买断"
}
