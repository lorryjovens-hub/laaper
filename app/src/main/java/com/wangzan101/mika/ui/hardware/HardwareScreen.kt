package com.wangzan101.mika.ui.hardware

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.hardware.HardwareDevice
import com.wangzan101.mika.hardware.HardwareScope
import com.wangzan101.mika.hardware.HardwareStore
import com.wangzan101.mika.hardware.PairingCode
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.PillTone
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.StatusPill
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.delay

/**
 * 硬件桌宠页（Laaper 新增）。
 *
 * 这一页解决的是「一台没有键盘屏幕的小东西怎么安全地接入手机」。
 * 完整协议见 `docs/laap-hardware-protocol.md`，这里是它的界面侧。
 *
 * 三个刻意的界面决定：
 *
 * 1. **配对码做得非常大。** 用户要把它念出来或抄到桌宠上，
 *    小字会让人反复确认、抄错、重来。数字用等宽字体，避免 1/l、0/O 混淆。
 *
 * 2. **每台设备的权限逐项可见。** 不是一句"已授权"，而是列出它到底能做什么。
 *    用户有权知道桌上那个东西能让他手机做什么——这条比界面好看重要。
 *
 * 3. **吊销是一个动作就生效的。** 不做二次确认弹窗，改成"吊销后不可恢复"的
 *    小字提示 + 立即生效。安全操作不该被确认框拖慢——真正该慢的是授权，不是撤销。
 */
@Composable
fun HardwareScreen(store: HardwareStore, onBack: () -> Unit) {
    val c = MikaTheme.colors
    var devices by remember { mutableStateOf(store.devices()) }
    var pairing by remember { mutableStateOf<PairingCode?>(null) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var exposing by remember { mutableStateOf(false) }

    // 在线状态是时间算出来的，所以要有个小时钟推着它走；不然页面开着也不会变
    LaunchedEffect(Unit) {
        while (true) {
            delay(5000)
            now = System.currentTimeMillis()
            devices = store.devices()
        }
    }

    PageScaffold("硬件桌宠", onBack) {
        ArisVoiceCard()
        Spacer(Modifier.height(8.dp))
        ArisAvatarCard()

        Spacer(Modifier.height(8.dp))
        GroupCard {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "让 ESP32 桌宠替你办事",
                    color = c.ink,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "配一台设备给它一把专属钥匙。它可以查状态、派任务、让手机念话，" +
                        "但永远碰不到屏幕操作——那样的事不该交给桌上的小东西。",
                    color = c.ink3,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        if (pairing == null) {
            GroupCard {
                Column(Modifier.padding(16.dp)) {
                    MikaButton(
                        text = "添加设备",
                        onClick = {
                            pairing = store.newPairingCode()
                            exposing = true
                        },
                    )
                }
            }
        } else {
            val p = pairing!!
            val remain = ((p.expiresAt - now) / 1000).coerceAtLeast(0)
            GroupCard {
                Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("在桌宠上输入这 6 位码", color = c.ink3, fontSize = 12.5.sp)
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        p.code.forEach { ch ->
                            Box(
                                Modifier
                                    .size(width = 42.dp, height = 54.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White.copy(alpha = 0.06f))
                                    .border(1.dp, c.edge, RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    ch.toString(),
                                    color = c.ink,
                                    fontSize = 26.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        if (remain > 0) "${remain / 60}:${(remain % 60).toString().padStart(2, '0')} 后失效" else "已失效",
                        color = if (remain > 0) c.ink3 else c.bad,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(Modifier.height(18.dp))
                    Text("手机地址", color = c.ink3, fontSize = 11.5.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        localIpv4()?.let { "http://$it:8765" } ?: "未连接 Wi-Fi",
                        color = c.ink2,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MikaButton(
                            text = "重新生成",
                            kind = com.wangzan101.mika.ui.components.ButtonKind.Secondary,
                            onClick = { pairing = store.newPairingCode(); now = System.currentTimeMillis() },
                        )
                        MikaButton(
                            text = "取消",
                            kind = com.wangzan101.mika.ui.components.ButtonKind.Secondary,
                            onClick = { store.cancelPairing(); pairing = null },
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        GroupLabel("已配对设备（${devices.count { !it.revoked }}）")
        if (devices.isEmpty()) {
            GroupCard {
                Column(Modifier.padding(16.dp)) {
                    Text("还没有设备", color = c.ink3, fontSize = 13.sp)
                }
            }
        } else {
            devices.forEach { d ->
                DeviceCard(
                    device = d,
                    now = now,
                    onScopes = { scopes -> store.setScopes(d.id, scopes); devices = store.devices() },
                    onRevoke = { store.revoke(d.id); devices = store.devices() },
                    onRemove = { store.remove(d.id); devices = store.devices() },
                )
                Spacer(Modifier.height(10.dp))
            }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            "设备令牌只保存在手机上（存的是哈希，不是明文）。设备丢了就在下面吊销它，立即生效。",
            color = c.ink3.copy(alpha = 0.72f),
            fontSize = 11.5.sp,
            lineHeight = 17.sp,
        )
        Spacer(Modifier.height(28.dp))

    }
}

@Composable
private fun DeviceCard(
    device: HardwareDevice,
    now: Long,
    onScopes: (Set<HardwareScope>) -> Unit,
    onRevoke: () -> Unit,
    onRemove: () -> Unit,
) {
    val c = MikaTheme.colors
    val online = device.isOnline(now)

    GroupCard {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(device.name, color = c.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                when {
                    device.revoked -> StatusPill("已吊销", PillTone.Neutral)
                    online -> StatusPill("在线", PillTone.Ok)
                    else -> StatusPill("离线", PillTone.Neutral)
                }
                Spacer(Modifier.weight(1f))
                Text(device.model.ifBlank { "—" }, color = c.ink3, fontSize = 11.sp)
            }

            Spacer(Modifier.height(6.dp))
            Text(
                "上次心跳 " + (device.lastSeenAt?.let { ago(it, now) } ?: "从未"),
                color = c.ink3.copy(alpha = 0.75f),
                fontSize = 11.5.sp,
            )

            if (!device.revoked) {
                Spacer(Modifier.height(14.dp))
                HardwareScope.entries.forEach { scope ->
                    val on = scope in device.scopeSet
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(scope.label, color = if (on) c.ink2 else c.ink3, fontSize = 13.sp)
                            Text(
                                scope.description,
                                color = c.ink3.copy(alpha = 0.66f),
                                fontSize = 11.sp,
                            )
                        }
                        Switch(
                            checked = on,
                            onCheckedChange = { checked ->
                                val next = device.scopeSet.toMutableSet()
                                if (checked) next.add(scope) else next.remove(scope)
                                onScopes(next)
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color(0xFF0A0A0B),
                                checkedTrackColor = Color(0xFFEDEDED),
                            ),
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!device.revoked) {
                    MikaButton(
                        text = "吊销",
                        kind = com.wangzan101.mika.ui.components.ButtonKind.Secondary,
                        onClick = onRevoke,
                    )
                }
                MikaButton(
                    text = "删除",
                    kind = com.wangzan101.mika.ui.components.ButtonKind.Secondary,
                    onClick = onRemove,
                )
            }
            Text(
                "吊销后该设备立即失去访问权，需重新配对才能再用。",
                color = c.ink3.copy(alpha = 0.6f),
                fontSize = 10.5.sp,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

private fun ago(then: Long, now: Long): String {
    val s = ((now - then) / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s} 秒前"
        s < 3600 -> "${s / 60} 分钟前"
        s < 86400 -> "${s / 3600} 小时前"
        else -> "${s / 86400} 天前"
    }
}

/**
 * 本机在局域网里的 IPv4。
 *
 * 只挑站点本地地址（192.168/10./172.16-31），因为桌宠和手机在同一个 Wi-Fi 下；
 * 拿到公网地址或虚拟网卡地址对用户没有意义，说错了反而是误导。
 */
private fun localIpv4(): String? = runCatching {
    java.net.NetworkInterface.getNetworkInterfaces().toList()
        .asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList().asSequence() }
        .filterIsInstance<java.net.Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }
        ?.hostAddress
}.getOrNull()
