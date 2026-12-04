package com.wangzan101.mika.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wangzan101.mika.remote.laap.LaapClient
import com.wangzan101.mika.remote.laap.LaapSettings
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.launch

/**
 * 连接电脑上的 LAAP（Laaper 新增）。
 *
 * 这一页解决的是一个具体的不对称：**手机能力被关在手机里，电脑能力被关在电脑里。**
 * 上游 Mika 只有「电脑连手机」，从来没有反方向。所以存在电脑里的记忆、跑在电脑上的
 * 工具，手机上一直看不见。
 *
 * 设计上守三条：
 *
 * 1. **不配就不连。** 地址为空时永远不发请求，不在局域网里乱扫。
 * 2. **「连上了」必须是「能用了」。** 点连接后要真的拿到工具列表才算成功，
 *    TCP 通了但握不上手不算——那只会让用户以为能用，然后每次调用都失败。
 * 3. **失败说人话。** 不显示 `IOException`，显示「连不上，检查电脑防火墙」。
 */
@Composable
fun LaapRemoteScreen(settings: LaapSettings, onBack: () -> Unit) {
    val c = MikaTheme.colors
    val config by settings.config.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var url by remember { mutableStateOf(config.url) }
    var token by remember { mutableStateOf(config.token) }
    var showToken by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var tools by remember { mutableStateOf<List<LaapClient.McpTool>>(emptyList()) }

    // 真正活着的那个连接。为 null 表示没连。
    // 不用 LaapClient 的 State 流来驱动 UI：这一页只有“连了/没连”两种可观测状态，
    // 而 client 本身会被整套替换（改地址重连），持有流反而要处理旧实例的残留值。
    var client by remember { mutableStateOf<LaapClient?>(null) }

    // 页面离开时断开：SSE 是长连接，留着就是一直耗电和流量
    DisposableEffect(Unit) {
        onDispose {
            client?.close()
            client = null
        }
    }

    PageScaffold("连接电脑", onBack) {

        Spacer(Modifier.height(8.dp))
        GroupCard {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "让手机用上电脑的 LAAP",
                    color = c.ink,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "电脑上跑着整库记忆和几百个工具。连上之后，手机能直接调它们——" +
                        "包括跨设备的记忆召回和把任务丢给电脑执行。",
                    color = c.ink3,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        GroupCard {
            Column(Modifier.padding(16.dp)) {
                Text("电脑地址", color = c.ink3, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                Field(
                    value = url,
                    onChange = { url = it },
                    placeholder = "192.168.1.5:8091",
                    keyboardType = KeyboardType.Uri,
                    mono = true,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "手机和电脑要在同一个 Wi-Fi。端口默认 8091（LAAP Hub）。",
                    color = c.ink3.copy(alpha = 0.7f),
                    fontSize = 11.sp,
                )

                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("访问令牌", color = c.ink3, fontSize = 12.sp)
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (showToken) "隐藏" else "显示",
                        color = c.ink2,
                        fontSize = 11.5.sp,
                        modifier = Modifier
                            .padding(4.dp)
                            .clickable(
                                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                indication = null,
                            ) { showToken = !showToken },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Field(
                    value = token,
                    onChange = { token = it },
                    placeholder = "电脑上 LAAP 的令牌（可留空）",
                    keyboardType = KeyboardType.Password,
                    mono = true,
                    masked = !showToken,
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f)) {
                MikaButton(
                    text = when {
                        busy -> "连接中…"
                        client != null -> "重新连接"
                        else -> "连接"
                    },
                    onClick = {
                        if (busy || url.isBlank()) return@MikaButton
                        busy = true
                        message = null
                        scope.launch {
                            // 用规范化后的地址，避免 "192.168.1.5" 这种漏端口的写法连不上
                            val normalized = LaapSettings.normalizeUrl(url)
                            url = normalized
                            settings.save(normalized, token, enabled = true)

                            client?.close()
                            val fresh = LaapClient(normalized, token)
                            val r = fresh.connect()
                            if (r.isSuccess) {
                                // 不要再调 fetchTools()：connect() 内部已经拉过并缓存了。
                                // 实测重复请求会失败并把已拿到的列表覆盖成空。
                                tools = fresh.cachedTools
                                client = fresh
                                message = "已连接，拿到 ${tools.size} 个工具"
                            } else {
                                fresh.close()
                                client = null
                                tools = emptyList()
                                message = "连不上。检查电脑是否在同一 Wi-Fi、8091 端口是否放行、令牌是否正确。"
                            }
                            busy = false
                        }
                    },
                    enabled = !busy && url.isNotBlank(),
                )
            }
            if (config.configured) {
                Box(Modifier.weight(0.5f)) {
                    MikaButton(
                        text = "断开",
                        kind = com.wangzan101.mika.ui.components.ButtonKind.Secondary,
                        onClick = {
                            settings.clear()
                            client?.close()
                            client = null
                            tools = emptyList()
                            message = "已清除配置"
                        },
                    )
                }
            }
        }

        message?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = if (it.startsWith("已")) c.ok else c.bad, fontSize = 12.5.sp, lineHeight = 18.sp)
        }

        if (tools.isNotEmpty()) {
            Spacer(Modifier.height(20.dp))
            Text("可用工具（前 12 个）", color = c.ink3, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            GroupCard {
                Column(Modifier.padding(12.dp)) {
                    tools.take(12).forEach { t ->
                        Row(Modifier.padding(vertical = 4.dp)) {
                            Text(
                                t.name,
                                color = c.ink2,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.width(150.dp),
                            )
                            Text(
                                t.description.take(40),
                                color = c.ink3.copy(alpha = 0.8f),
                                fontSize = 11.sp,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))
        Text(
            "令牌等价于电脑上 LAAP 的全部权限，加密存在本机。不用时清掉配置，SSE 长连接会立刻断开。",
            color = c.ink3.copy(alpha = 0.7f),
            fontSize = 11.5.sp,
            lineHeight = 17.sp,
        )
        Spacer(Modifier.height(28.dp))

    }
}

/** 占位已删除：连接逻辑内联在按钮里，不再需要单独的 tryConnect。 */

@Composable
private fun Field(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType,
    mono: Boolean = false,
    masked: Boolean = false,
) {
    val c = MikaTheme.colors
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.04f))
            .border(1.dp, c.edge.copy(alpha = 0.9f), RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = LocalTextStyle.current.copy(
                color = c.ink,
                fontSize = 14.sp,
                fontFamily = if (mono) FontFamily.Monospace else null,
            ),
            cursorBrush = SolidColor(c.ink),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(placeholder, color = c.ink3.copy(alpha = 0.5f), fontSize = 13.5.sp)
                }
                inner()
            },
        )
    }
}
