package com.wangzan101.mika.ui.mirror

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wangzan101.mika.remote.laap.TerminalSettings
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.voice.SpeechEngineSpec
import com.wangzan101.mika.voice.SpeechEvent
import com.wangzan101.mika.voice.SpeechSession
import com.wangzan101.mika.voice.VoiceSource
import kotlinx.coroutines.launch

/**
 * 看电脑画面，并且能直接对它说话（Laaper 新增）。
 *
 * ## 它和「连接电脑」那一页的区别
 *
 * - 那一页连的是 8091（MCP Hub）：让我在电脑上跑命令。
 * - 这一页连的是 8092（Terminal）：把画面推过来，并且能把触摸变成鼠标键盘。
 *
 * 两件事、两张凭证、两个页面。不合并，是因为「能跑命令」和「能看屏幕+能操作」
 * 是两种不同分量的权限，混在一起会让用户失去对边界的感知。
 *
 * ## 为什么语音必须走原生
 *
 * 画面本身是网页，但网页里的麦克风在 `http://192.168.x.x` 下不可用——
 * 浏览器的安全上下文规则拦死了。而给局域网服务配 HTTPS 证书又要用户手动信任。
 * 所以录音走 Android 原生（[VoiceSource]），识别完的文字再回填给对话。
 *
 * ## 语音用的是哪一家
 *
 * 不在这里决定。系统自带的识别、用户配的服务商（含豆包）之间怎么选，
 * 已经由 [VoiceSource.spec] 按「用户选择 → 手机能力 → 现有服务商」排好序了。
 * 这一页只负责「按下、说话、松开、拿到字」，不重复一遍同样的判断。
 */
@Composable
fun MirrorScreen(
    settings: TerminalSettings,
    voice: VoiceSource,
    onBack: () -> Unit,
    onSpeak: (String) -> Unit,
) {
    val c = MikaTheme.colors
    val cfg by settings.config.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // ── 横屏 ────────────────────────────────────────
    // 手机竖着时，16:9 的画面只能占中间一条（390×219 个 CSS 像素），字小到看不清。
    // 要的是「把手机横过来」——不是把画面转 90°（转过去的字要歪着头读）。
    // 离开这一页就还回去，不能把别的页面也锁在横屏里。
    val activity = remember(context) { findActivity(context) }
    var landscape by remember { mutableStateOf(false) }
    fun setLandscape(on: Boolean) {
        landscape = on
        activity?.requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    var url by remember { mutableStateOf(cfg.url) }
    var token by remember { mutableStateOf(cfg.token) }
    var webView by remember { mutableStateOf<WebView?>(null) }

    // ── 语音状态 ────────────────────────────────────────
    var session by remember { mutableStateOf<SpeechSession?>(null) }
    var holding by remember { mutableStateOf(false) }
    var heard by remember { mutableStateOf("") }
    var showVoicePanel by remember { mutableStateOf(false) }

    // 引擎能力：不可用时不给按钮。显示一个按了没反应的麦克风，比没有更糟。
    // 判断放在 Unavailable 这个分支上，而不是「spec 是不是 null」——
    // VoiceSource.spec() 总是会给一个值，不可用也是一种明确的结论。
    val voiceOk = remember { runCatching { voice.spec() }.getOrNull()
        ?.let { it !is SpeechEngineSpec.Unavailable } ?: false }

    BackHandler(enabled = true) {
        if (showVoicePanel) showVoicePanel = false else onBack()
    }

    if (!cfg.configured) {
        // ── 首次配置 ────────────────────────────────────
        MirrorSetup(
            url = url, token = token,
            onUrl = { url = it }, onToken = { token = it },
            onBack = onBack,
            onSave = { settings.save(url, token) },
        )
        return
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {

        // ── 画面 ────────────────────────────────────────
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    // 必须写 this.settings：外层有个同名参数（TerminalSettings），
                    // 不写 this 会直接报到参数上去，报的错是“找不到 javaScriptEnabled”。
                    this.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        builtInZoomControls = false
                        displayZoomControls = false
                        // 页面用 query 带令牌，不需要 cookie
                        setSupportZoom(false)
                    }
                    setBackgroundColor(android.graphics.Color.BLACK)
                    overScrollMode = WebView.OVER_SCROLL_NEVER
                    // 页面自己会处理触摸→鼠标事件，WebView 不该再插一脚
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(v: WebView?, u: String?, f: Bitmap?) {
                            super.onPageStarted(v, u, f)
                        }
                    }
                    loadUrl(cfg.webUrl)
                    webView = this
                }
            },
            onRelease = { it.destroy() },
        )

        // ── 顶部返回 ────────────────────────────────────
        Row(
            Modifier.statusBarsPadding().padding(14.dp)
                .align(Alignment.TopStart),
        ) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(20.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable { onBack() },
                contentAlignment = Alignment.Center,
            ) {
                Text("‹", color = Color.White, fontSize = 24.sp)
            }
        }

        // ── 横屏 / 竖屏 ────────────────────────────────
        Row(
            Modifier.statusBarsPadding().padding(14.dp)
                .align(Alignment.TopEnd),
        ) {
            Box(
                Modifier.height(40.dp).clip(RoundedCornerShape(20.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable { setLandscape(!landscape) }
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (landscape) "竖屏" else "横屏",
                    color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                )
            }
        }

        // ── 底部语音条 ──────────────────────────────────
        Column(
            Modifier.align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (holding && heard.isNotBlank()) {
                Text(
                    heard,
                    color = Color.White,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 14.dp, vertical = 9.dp)
                        .width(280.dp),
                )
                Spacer(Modifier.height(12.dp))
            }

            if (!voiceOk) {
                Text(
                    "这台设备没有可用的语音识别，去聊天页输入也行",
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 11.5.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color.Black.copy(alpha = 0.6f))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                )
            } else {
                Box(
                    Modifier
                        .size(if (holding) 76.dp else 64.dp)
                        .clip(RoundedCornerShape(100))
                        .background(
                            if (holding) c.bad.copy(alpha = 0.92f)
                            else Color.White.copy(alpha = 0.14f)
                        )
                        .border(
                            1.5.dp,
                            Color.White.copy(alpha = if (holding) 0.5f else 0.28f),
                            RoundedCornerShape(100),
                        )
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    heard = ""
                                    holding = true
                                    val s = runCatching { voice.start() }.getOrNull()
                                    session = s
                                    if (s != null) {
                                        scope.launch {
                                            s.events.collect { e ->
                                                when (e) {
                                                    is SpeechEvent.Partial ->
                                                        heard = (e.stable + e.tail).trim()
                                                    is SpeechEvent.Final -> {
                                                        val t = e.text.trim()
                                                        if (t.isNotEmpty()) {
                                                            showVoicePanel = true
                                                            heard = t
                                                        }
                                                    }
                                                    is SpeechEvent.Failed -> {
                                                        heard = ""
                                                    }
                                                    else -> Unit
                                                }
                                            }
                                        }
                                    }
                                    tryAwaitRelease()
                                    holding = false
                                    session?.release()
                                    session = null
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (holding) "松开发送" else "按住说话",
                        color = Color.White,
                        fontSize = if (holding) 12.sp else 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // ── 识别结果确认 ────────────────────────────────
        if (showVoicePanel) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier
                        .padding(28.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(c.surface)
                        .padding(20.dp),
                ) {
                    Text("说给 aris", color = c.ink3, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    Text(heard, color = c.ink, fontSize = 15.sp, lineHeight = 23.sp)
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(1f)) {
                            MikaButton(
                                text = "发出去",
                                onClick = {
                                    showVoicePanel = false
                                    val t = heard
                                    heard = ""
                                    if (t.isNotEmpty()) onSpeak(t)
                                },
                            )
                        }
                        Box(Modifier.weight(0.55f)) {
                            MikaButton(
                                text = "重说",
                                kind = com.wangzan101.mika.ui.components.ButtonKind.Secondary,
                                onClick = { showVoicePanel = false; heard = "" },
                            )
                        }
                    }
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            session?.cancel()
            session = null
            // 离开画面页：把屏幕方向还给系统
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

/** 沿着 ContextWrapper 往上找 Activity（Compose 里 LocalContext 不一定就是它）。 */
private tailrec fun findActivity(c: Context): Activity? = when (c) {
    is Activity -> c
    is ContextWrapper -> findActivity(c.baseContext)
    else -> null
}

@Composable
private fun MirrorSetup(
    url: String, token: String,
    onUrl: (String) -> Unit, onToken: (String) -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    val c = MikaTheme.colors
    Column(
        Modifier.fillMaxSize().background(c.bg)
            .statusBarsPadding().navigationBarsPadding()
            .padding(22.dp),
    ) {
        Spacer(Modifier.height(20.dp))
        Text("看电脑画面", color = c.ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        Text(
            "电脑上跑着 LAAP Terminal 时，这里能看到它的实时画面，点一下就是在电脑上点。\n" +
                "令牌在电脑的 D:\\LAAP\\_state\\terminal.token，和「连接电脑」那把不是同一把——" +
                "这把能让手机操作这台电脑。",
            color = c.ink3, fontSize = 13.sp, lineHeight = 21.sp,
        )
        Spacer(Modifier.height(24.dp))

        Text("电脑地址", color = c.ink3, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        MirrorField(url, onUrl, "192.168.10.22:8092", false)
        Spacer(Modifier.height(18.dp))

        Text("画面令牌", color = c.ink3, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        MirrorField(token, onToken, "粘贴 terminal.token 的内容", true)

        Spacer(Modifier.height(24.dp))
        MikaButton(
            text = "连接",
            onClick = onSave,
            enabled = url.isNotBlank() && token.isNotBlank(),
        )
        Spacer(Modifier.height(12.dp))
        Box(Modifier.fillMaxWidth()) {
            MikaButton(text = "返回", kind = com.wangzan101.mika.ui.components.ButtonKind.Secondary, onClick = onBack)
        }
    }
}

@Composable
private fun MirrorField(
    value: String, onChange: (String) -> Unit,
    placeholder: String, mono: Boolean,
) {
    val c = MikaTheme.colors
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.04f))
            .border(1.dp, c.edge.copy(alpha = 0.9f), RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = LocalTextStyle.current.copy(
                color = c.ink, fontSize = 14.sp,
                fontFamily = if (mono) FontFamily.Monospace else null,
            ),
            cursorBrush = SolidColor(c.ink),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(placeholder, color = c.ink3.copy(alpha = 0.5f), fontSize = 13.sp)
                }
                inner()
            },
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun rememberWebViewKey(url: String): String = remember(url) { url }
