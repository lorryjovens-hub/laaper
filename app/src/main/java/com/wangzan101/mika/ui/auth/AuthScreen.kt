package com.wangzan101.mika.ui.auth

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Canvas
import com.wangzan101.mika.account.AccountManager
import com.wangzan101.mika.account.AccountState
import com.wangzan101.mika.account.AuthError
import com.wangzan101.mika.account.OtpResult
import com.wangzan101.mika.account.OtpThrottle
import com.wangzan101.mika.account.PhoneNumber
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 登录页（Laaper 新增）。
 *
 * 设计语言取自 LAAP 设计馆的两件馆藏：
 * - **LD-1494 auth-page**：极暗底 + 大量留白 + 反白按钮，靠字号与字重建立层级而不是靠颜色
 * - **LD-1363 bento-pricing**：12px 点阵纹理 + 45° 旋转的大尺寸径向光斑
 *
 * 动效参数取自 LD-1494 的源码摘录：spring(stiffness 500, damping 25)——
 * 快、几乎不过冲、停在目标值上不抖。慢的弹簧看起来"高级"，但那是展示用的，
 * 登录这种高频操作要的是"立刻到位"。
 *
 * 一种刻意的取舍：**微信登录先做成可见但不可用的状态**，而不是藏起来。
 * 藏起来用户不知道我们有这个计划；做成假的可点更糟——点下去没反应是最伤信任的。
 * 所以它在那儿，写着"即将支持"，点了给一句解释。
 */
@Composable
fun AuthScreen(
    account: AccountManager,
    throttle: OtpThrottle,
    onBack: () -> Unit,
    onDone: () -> Unit,
) {
        MikaTheme(dark = true) {
    val c = MikaTheme.colors
    val scope = rememberCoroutineScope()

    // 初始阶段看后端能力：手机验证码可用就从手机号开始（老用户习惯），
    // 否则直接进邮箱密码（LAAP 统一身份没有短信通道）。
    var stage by remember {
        mutableStateOf(if (account.supportsPhoneOtp) Stage.Phone else Stage.Password)
    }
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    var countdown by remember { mutableIntStateOf(0) }

    // 倒计时：每秒减一，到 0 停。用 LaunchedEffect 而不是 while 循环，
    // 因为 stage 变了协程要自动取消——否则重进页面会有两个倒计时同时跑。
    LaunchedEffect(countdown) {
        if (countdown > 0) {
            delay(1000)
            countdown -= 1
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0xFF050506))) {
        AuthBackground()

        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 28.dp),
        ) {
            // 返回：只在验证码阶段显示，第一屏不需要"返回"——退出去才是逃跑
            Spacer(Modifier.height(8.dp))
            Box(Modifier.height(40.dp).fillMaxWidth()) {
                if (stage == Stage.Code) {
                    Text(
                        "‹  换个号码",
                        color = c.ink3,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                stage = Stage.Phone
                                code = ""
                                error = null
                            },
                    )
                }
            }

            Spacer(Modifier.height(40.dp))

            StaggeredIn(delayMs = 0) {
                Text(
                    "Laaper",
                    color = c.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 2.sp,
                )
            }

            Spacer(Modifier.height(18.dp))

            StaggeredIn(delayMs = 70) {
                Text(
                    "让数字生命\n住进你的手机",
                    color = c.ink,
                    fontSize = 34.sp,
                    lineHeight = 44.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            Spacer(Modifier.height(12.dp))

            StaggeredIn(delayMs = 140) {
                Text(
                    "不开账号也能用全部功能。\n登录只是把记忆带到别的设备上。",
                    color = c.ink3,
                    fontSize = 14.sp,
                    lineHeight = 22.sp,
                )
            }

            Spacer(Modifier.weight(1f))

            // 两阶段的内容切换：横向滑入滑出，方向与心理模型一致（前进向右）
            AnimatedContent(
                targetState = stage,
                transitionSpec = {
                    (slideInHorizontally(tween(320)) { if (targetState == Stage.Code) it / 3 else -it / 3 } + fadeIn(tween(220)))
                        .togetherWith(
                            slideOutHorizontally(tween(320)) { if (targetState == Stage.Code) -it / 3 else it / 3 } + fadeOut(tween(160)),
                        )
                },
                label = "auth-stage",
            ) { s ->
                Column {
                    when (s) {
                        Stage.Phone -> PhoneEntry(
                            phone = phone,
                            onPhone = { phone = it.filter { ch -> ch.isDigit() }.take(11) },
                            busy = busy,
                            onSend = {
                                val e164 = PhoneNumber.toE164(phone)
                                if (e164 == null) {
                                    error = "请填写 11 位手机号"
                                } else {
                                    when (val d = throttle.check(e164)) {
                                        is OtpThrottle.Decision -> if (!d.allowed) {
                                            error = when (d.verdict) {
                                                OtpThrottle.Verdict.Cooldown -> "刚发过，${d.waitSeconds} 秒后可重发"
                                                OtpThrottle.Verdict.HourlyLimit -> "这个号码今天发得有点多，请稍后再试"
                                                OtpThrottle.Verdict.DailyLimit -> "本机今天的验证码次数用完了"
                                                OtpThrottle.Verdict.Allow -> null
                                            }
                                        }
                                    }
                                    if (error == null && !busy) {
                                        busy = true
                                        scope.launch {
                                            when (val r = account.sendPhoneCode(e164)) {
                                                is OtpResult.Sent -> {
                                                    throttle.record(e164)
                                                    stage = Stage.Code
                                                    countdown = 60
                                                    // 服务端还在 mock 短信时会把码直接给我们；
                                                    // 显示出来，否则测试时每发一次都要去看服务端日志。
                                                    hint = r.devCode?.let { "开发模式：验证码 $it（短信未接入，码直接显示）" }
                                                        ?: "验证码已发到 ${PhoneNumber.mask(phone)}"
                                                    error = null
                                                }
                                                is OtpResult.Failed -> error = r.error.userMessage()
                                            }
                                            busy = false
                                        }
                                    }
                                }
                            },
                            onSwitchPassword = { stage = Stage.Password },
                            onSwitchRegister = { stage = Stage.Register },
                        )

                        Stage.Password -> PasswordEntry(
                            account = account,
                            onDone = onDone,
                            onSwitchRegister = { stage = Stage.Register },
                            onSwitchPhone = if (account.supportsPhoneOtp) ({ stage = Stage.Phone }) else null,
                        )

                        Stage.Register -> RegisterEntry(
                            account = account,
                            onDone = onDone,
                            onSwitchLogin = { stage = Stage.Password },
                        )

                        Stage.Code -> CodeEntry(
                            code = code,
                            onCode = { code = it.filter { ch -> ch.isDigit() }.take(6) },
                            busy = busy,
                            countdown = countdown,
                            onResend = {
                                val e164 = PhoneNumber.toE164(phone) ?: return@CodeEntry
                                if (countdown > 0 || busy) return@CodeEntry
                                busy = true
                                scope.launch {
                                    when (val r = account.sendPhoneCode(e164)) {
                                        is OtpResult.Sent -> {
                                            throttle.record(e164)
                                            countdown = 60
                                            if (r.devCode != null) {
                                                hint = "开发模式：验证码 ${r.devCode}（短信未接入，码直接显示）"
                                            }
                                            error = null
                                        }
                                        is OtpResult.Failed -> error = r.error.userMessage()
                                    }
                                    busy = false
                                }
                            },
                            onSubmit = {
                                val e164 = PhoneNumber.toE164(phone)
                                if (e164 == null) {
                                    error = "号码有误，请返回重填"
                                } else if (code.length < 6) {
                                    error = "请输入 6 位验证码"
                                } else if (!busy) {
                                    busy = true
                                    scope.launch {
                                        val err = account.verifyPhone(e164, code)
                                        if (err == null) onDone() else error = err.userMessage()
                                        busy = false
                                    }
                                }
                            },
                        )
                    }

                    Spacer(Modifier.height(16.dp))

                    // 错误与提示：同一位置，不同颜色。不让布局跳动
                    val msg = error ?: hint
                    if (msg != null) {
                        Text(
                            msg,
                            color = if (error != null) c.bad else c.ink3,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                        )
                    }

                    Spacer(Modifier.height(20.dp))
                    WeChatRow()
                    Spacer(Modifier.height(24.dp))
                    Text(
                        "继续即表示同意《用户协议》与《隐私政策》",
                        color = c.ink3.copy(alpha = 0.62f),
                        fontSize = 11.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {},
                    )
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }

        }}

/**
 * 邮箱 / 用户名 + 密码登录。
 *
 * 这个入口存在的理由：LAAP 统一身份没有短信通道，手机号那条路走不通。
 * 字段叫“账号”而不是“邮箱”是故意的——主站允许用用户名登录，限制成邮箱会把一部分人挡在外面。
 */
@Composable
private fun PasswordEntry(
    account: AccountManager,
    onDone: () -> Unit,
    onSwitchRegister: () -> Unit,
    onSwitchPhone: (() -> Unit)?,
) {
    val c = MikaTheme.colors
    val scope = rememberCoroutineScope()
    var accountText by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column {
        Text("账号", color = c.ink3, fontSize = 12.sp, letterSpacing = 1.sp)
        Spacer(Modifier.height(10.dp))
        FieldShell {
            BasicTextField(
                value = accountText,
                onValueChange = { accountText = it.trim() },
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(color = c.ink, fontSize = 17.sp),
                cursorBrush = SolidColor(c.ink),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    if (accountText.isEmpty()) {
                        Text("邮箱或用户名", color = c.ink3.copy(alpha = 0.5f), fontSize = 17.sp)
                    }
                    inner()
                },
            )
        }

        Spacer(Modifier.height(14.dp))
        Text("密码", color = c.ink3, fontSize = 12.sp, letterSpacing = 1.sp)
        Spacer(Modifier.height(10.dp))
        FieldShell {
            BasicTextField(
                value = password,
                onValueChange = { password = it },
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(color = c.ink, fontSize = 17.sp),
                cursorBrush = SolidColor(c.ink),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    if (password.isEmpty()) {
                        Text("••••••••", color = c.ink3.copy(alpha = 0.5f), fontSize = 17.sp)
                    }
                    inner()
                },
            )
        }

        if (error != null) {
            Spacer(Modifier.height(10.dp))
            Text(error!!, color = Color(0xFFFF6B6B), fontSize = 13.sp)
        }

        Spacer(Modifier.height(18.dp))
        PrimaryAction(
            text = if (busy) "登录中…" else "登录",
            enabled = accountText.isNotBlank() && password.isNotBlank() && !busy,
            onClick = {
                error = null
                busy = true
                scope.launch {
                    val e = account.signIn(accountText, password)
                    busy = false
                    if (e == null) onDone() else error = e.userMessage()
                }
            },
        )

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            if (account.supportsRegister) {
                Text(
                    "没有账号？注册",
                    color = c.ink3,
                    fontSize = 13.sp,
                    modifier = Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onSwitchRegister() },
                )
            }
            onSwitchPhone?.let { switch ->
                Text(
                    "用手机号登录",
                    color = c.ink3,
                    fontSize = 13.sp,
                    modifier = Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { switch() },
                )
            }
        }
    }
}

/**
 * 注册：用户名 + 邮箱 + 密码。
 *
 * 三个字段都是必填——LAAP 账号靠邮箱认人（网关的 SSO 映射、密码找回都依赖它），
 * 少了邮箱就会多出一批“换种登录方式就找不到自己”的账号。
 */
@Composable
private fun RegisterEntry(
    account: AccountManager,
    onDone: () -> Unit,
    onSwitchLogin: () -> Unit,
) {
    val c = MikaTheme.colors
    val scope = rememberCoroutineScope()
    var username by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // 注册一律要邮箱。
    //
    // 原来 lcm 后端不要邮箱（本地用户表以 username 为唯一键），但那条路走的是
    // /register——只写本地 D1，建出来的账号在 laap.cn 统一身份里没有 convex_id。
    // 现在改走 /unified-register，主源（Convex）的契约是 username + email + password，
    // 邮箱是官网上找回密码的唯一凭据，所以这里必须让用户填。
    //
    // 不按 backendKind 分支了：不管哪个后端，没有邮箱的账号都不是一个完整的账号。
    val needsEmail = true

    val emailOk = !needsEmail || (email.contains("@") && email.contains(".") && email.length >= 6)
    val canSubmit = username.length >= 2 && emailOk && password.length >= 8 && !busy

    Column {
        Text("用户名", color = c.ink3, fontSize = 12.sp, letterSpacing = 1.sp)
        Spacer(Modifier.height(10.dp))
        FieldShell {
            BasicTextField(
                value = username,
                onValueChange = { username = it.trim().take(20) },
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(color = c.ink, fontSize = 17.sp),
                cursorBrush = SolidColor(c.ink),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    if (username.isEmpty()) {
                        Text("2-20 个字符", color = c.ink3.copy(alpha = 0.5f), fontSize = 17.sp)
                    }
                    inner()
                },
            )
        }

        if (needsEmail) {
            Spacer(Modifier.height(14.dp))
            Text("邮箱", color = c.ink3, fontSize = 12.sp, letterSpacing = 1.sp)
            Spacer(Modifier.height(10.dp))
            FieldShell {
                BasicTextField(
                    value = email,
                    onValueChange = { email = it.trim() },
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(color = c.ink, fontSize = 17.sp),
                    cursorBrush = SolidColor(c.ink),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth(),
                    decorationBox = { inner ->
                        if (email.isEmpty()) {
                            Text("name@example.com", color = c.ink3.copy(alpha = 0.5f), fontSize = 17.sp)
                        }
                        inner()
                    },
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Text("密码", color = c.ink3, fontSize = 12.sp, letterSpacing = 1.sp)
        Spacer(Modifier.height(10.dp))
        FieldShell {
            BasicTextField(
                value = password,
                onValueChange = { password = it },
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(color = c.ink, fontSize = 17.sp),
                cursorBrush = SolidColor(c.ink),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    if (password.isEmpty()) {
                        Text("至少 8 位", color = c.ink3.copy(alpha = 0.5f), fontSize = 17.sp)
                    }
                    inner()
                },
            )
        }

        if (error != null) {
            Spacer(Modifier.height(10.dp))
            Text(error!!, color = Color(0xFFFF6B6B), fontSize = 13.sp)
        }

        Spacer(Modifier.height(18.dp))
        PrimaryAction(
            text = if (busy) "创建中…" else "创建账号",
            enabled = canSubmit,
            onClick = {
                error = null
                busy = true
                scope.launch {
                    val e = account.register(username, email, password)
                    busy = false
                    if (e == null) onDone() else error = e.userMessage()
                }
            },
        )

        Spacer(Modifier.height(16.dp))
        Text(
            "已有账号？登录",
            color = c.ink3,
            fontSize = 13.sp,
            modifier = Modifier.clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onSwitchLogin() },
        )
    }
}

private enum class Stage { Phone, Code, Password, Register }

/**
 * 背景：点阵 + 缓慢旋转的光晕。
 *
 * 点阵用 12dp 间距、0.5dp 半径、alpha 0.05——刚好在"能感知到有纹理"与
 * "忍不住去数点"之间。馆藏 LD-1363 用的是同样量级（12px 网格）。
 *
 * 光晕每 90 秒转一圈：慢到看不出在动，但盯着看会觉得背景是活的。
 * 这是最省电的"高级感"——只有一个 float 在变，没有逐帧重绘位图。
 */
@Composable
private fun AuthBackground() {
    val transition = rememberInfiniteTransition(label = "auth-bg")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(90_000, easing = LinearEasing), RepeatMode.Restart),
        label = "glow-rotation",
    )
    val breathe by transition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(6_000), RepeatMode.Reverse),
        label = "glow-breathe",
    )

    Canvas(Modifier.fillMaxSize()) {
        drawDotGrid()
        drawGlow(angle, breathe)
    }
}

private fun DrawScope.drawDotGrid() {
    val step = 12.dp.toPx()
    val radius = 0.5.dp.toPx()
    val color = Color.White.copy(alpha = 0.05f)
    var y = step / 2
    while (y < size.height) {
        var x = step / 2
        while (x < size.width) {
            drawCircle(color, radius, Offset(x, y))
            x += step
        }
        y += step
    }
}

private fun DrawScope.drawGlow(angleDeg: Float, scale: Float) {
    val center = Offset(size.width * 0.5f, size.height * 0.18f)
    val radius = size.maxDimension * 0.62f * scale
    // 冷白偏紫的一层，很淡；再叠一层更淡的暖白制造纵深
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                Color(0xFF6B5CE7).copy(alpha = 0.10f),
                Color(0xFF6B5CE7).copy(alpha = 0.03f),
                Color.Transparent,
            ),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
    )
    // 旋转的细长光带：用极扁的椭圆模拟，角度随时间转
    val rad = Math.toRadians(angleDeg.toDouble())
    val dx = kotlin.math.cos(rad).toFloat()
    val dy = kotlin.math.sin(rad).toFloat()
    drawLine(
        brush = Brush.linearGradient(
            listOf(Color.Transparent, Color.White.copy(alpha = 0.05f), Color.Transparent),
        ),
        start = Offset(center.x - dx * radius, center.y - dy * radius * 0.18f),
        end = Offset(center.x + dx * radius, center.y + dy * radius * 0.18f),
        strokeWidth = 1.dp.toPx(),
    )
}

/** 入场：淡入 + 上移 12dp，弹簧 500/25。故意做成一列，靠 delay 形成错落。 */
@Composable
private fun StaggeredIn(delayMs: Int, content: @Composable () -> Unit) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(delayMs.toLong())
        progress.animateTo(1f, spring(dampingRatio = 25f / 10f, stiffness = 500f))
    }
    Box(
        Modifier
            .graphicsLayer {
                alpha = progress.value
                translationY = (1f - progress.value) * 12.dp.toPx()
            },
    ) { content() }
}

@Composable
private fun PhoneEntry(
    phone: String,
    onPhone: (String) -> Unit,
    busy: Boolean,
    onSend: () -> Unit,
    onSwitchPassword: () -> Unit,
    onSwitchRegister: () -> Unit,
) {
    val c = MikaTheme.colors
    Column {
        Text("手机号", color = c.ink3, fontSize = 12.sp, letterSpacing = 1.sp)
        Spacer(Modifier.height(10.dp))
        FieldShell {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("+86", color = c.ink3, fontSize = 16.sp)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.width(1.dp).height(18.dp).background(c.hair))
                Spacer(Modifier.width(10.dp))
                BasicTextField(
                    value = phone,
                    onValueChange = onPhone,
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(color = c.ink, fontSize = 17.sp),
                    cursorBrush = SolidColor(c.ink),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    modifier = Modifier.weight(1f),
                    decorationBox = { inner ->
                        if (phone.isEmpty()) {
                            Text("请输入手机号", color = c.ink3.copy(alpha = 0.5f), fontSize = 17.sp)
                        }
                        inner()
                    },
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        PrimaryAction(
            text = if (busy) "发送中…" else "获取验证码",
            enabled = phone.length == 11 && !busy,
            onClick = onSend,
        )
        // 这一屏必须有退路。
        //
        // 手机验证码一开，登录默认就落在这里。但「码发不出去」是真实会发生的事：
        // 服务端还在 mock 短信（只有白名单号码能收到）、短信通道故障、号码填错。
        // 没有下面两个入口，用户在这屏就是死路——只能卸载重装。
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            LinkText("用密码登录") { onSwitchPassword() }
            LinkText("注册新账号") { onSwitchRegister() }
        }
    }
}

/** 底部跳转链接。样式固定，不再让每个入口自己写一遍 clickable + indication。 */
@Composable
private fun LinkText(text: String, onClick: () -> Unit) {
    val c = MikaTheme.colors
    Text(
        text,
        color = c.ink3,
        fontSize = 13.sp,
        modifier = Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
        ) { onClick() },
    )
}

@Composable
private fun CodeEntry(
    code: String,
    onCode: (String) -> Unit,
    busy: Boolean,
    countdown: Int,
    onResend: () -> Unit,
    onSubmit: () -> Unit,
) {
    val c = MikaTheme.colors
    Column {
        Text("验证码", color = c.ink3, fontSize = 12.sp, letterSpacing = 1.sp)
        Spacer(Modifier.height(10.dp))
        FieldShell {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(
                    value = code,
                    onValueChange = onCode,
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(
                        color = c.ink,
                        fontSize = 24.sp,
                        letterSpacing = 8.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    cursorBrush = SolidColor(c.ink),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.weight(1f),
                    decorationBox = { inner ->
                        if (code.isEmpty()) {
                            Text("6 位数字", color = c.ink3.copy(alpha = 0.5f), fontSize = 17.sp, letterSpacing = 0.sp)
                        }
                        inner()
                    },
                )
                Text(
                    if (countdown > 0) "${countdown}s" else "重发",
                    color = if (countdown > 0) c.ink3.copy(alpha = 0.55f) else c.ink2,
                    fontSize = 13.sp,
                    modifier = Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = countdown == 0 && !busy,
                    ) { onResend() },
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        PrimaryAction(
            text = if (busy) "验证中…" else "登录",
            enabled = code.length == 6 && !busy,
            onClick = onSubmit,
        )
    }
}

/** 输入框外壳。统一圆角与描边，聚焦态在 TextField 自身不处理——保持视觉稳定。 */
@Composable
private fun FieldShell(content: @Composable () -> Unit) {
    val c = MikaTheme.colors
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.04f))
            .border(1.dp, c.edge.copy(alpha = 0.9f), RoundedCornerShape(10.dp))
            .padding(horizontal = 16.dp, vertical = 16.dp),
    ) { content() }
}

/**
 * 主按钮：反白（浅底深字），与馆藏 LD-1494 的按钮一致。
 *
 * 按下时 scale 0.97 而非 0.9——登录按钮连续按两下是很常见的，
 * 缩太狠会让第二次按不到。弹簧用 500/25：立即到位，不弹。
 */
@Composable
private fun PrimaryAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 25f / 10f, stiffness = 500f),
        label = "btn-scale",
    )
    Box(
        Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(RoundedCornerShape(10.dp))
            .background(if (enabled) Color(0xFFEDEDED) else Color(0xFF1A1A1C))
            .clickable(
                interactionSource = source,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (enabled) Color(0xFF0A0A0B) else Color(0xFF6A6A70),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * 微信入口。
 *
 * 现在是**可见但不可用**：写着"即将支持"，点了给解释。
 * 这么做而不是隐藏，是因为隐藏会让用户以为我们没打算做；
 * 做成假的可点更糟——点下去毫无反应最伤信任。
 */
@Composable
private fun WeChatRow() {
    val c = MikaTheme.colors
    var tapped by remember { mutableStateOf(false) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).height(1.dp).background(c.hair))
            Text("或", color = c.ink3.copy(alpha = 0.6f), fontSize = 11.sp, modifier = Modifier.padding(horizontal = 12.dp))
            Box(Modifier.weight(1f).height(1.dp).background(c.hair))
        }
        Spacer(Modifier.height(18.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .border(1.dp, c.edge.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { tapped = true }
                .padding(vertical = 15.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("微信扫码登录 · 即将支持", color = c.ink3, fontSize = 14.sp)
        }
        if (tapped) {
            Spacer(Modifier.height(10.dp))
            Text(
                "扫码登录需要公众号服务号配合，正在接入。当前可先用手机号登录。",
                color = c.ink3.copy(alpha = 0.8f),
                fontSize = 11.5.sp,
                lineHeight = 17.sp,
            )
        }
    }
}
