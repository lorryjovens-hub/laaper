package com.wangzan101.mika.ui.hardware

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal fun avatarGrant(link: String): Pair<String, String>? {
    val url = link.trim().toHttpUrlOrNull() ?: return null
    val token = url.fragment ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.query != null || url.encodedPath != "/avatar" ||
        !Regex("[A-Za-z0-9_-]{43}").matches(token)) return null
    return url.newBuilder().fragment(null).encodedPath("/v1").build().toString() to token
}

internal fun motionCsv(profile: Int, sensitivity: Int, strength: Int, flags: Int): String {
    require(profile in 0..3 && sensitivity in 0..100 && strength in 0..100 && flags in 0..15)
    return listOf(profile, sensitivity, strength, flags).joinToString(",")
}

private val client by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(90,TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
}

@Composable
internal fun ArisAvatarCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MikaTheme.colors
    var link by remember { mutableStateOf("") }
    var device by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var supportsMotion by remember { mutableStateOf(false) }
    var hasArtwork by remember { mutableStateOf(false) }
    var profile by remember { mutableStateOf(0) }
    var gain by remember { mutableStateOf(68) }
    var strength by remember { mutableStateOf(70) }
    var flags by remember { mutableStateOf(15) }
    var model by remember { mutableStateOf<Uri?>(null) }
    var cover by remember { mutableStateOf<Uri?>(null) }
    val filePicker = rememberLauncherForActivityResult(OpenDocument()) { model = it; cover = null }
    val coverPicker = rememberLauncherForActivityResult(OpenDocument()) { cover = it }
    val grant = avatarGrant(link)
    fun execute(upload: Boolean, retune: Boolean = false) {
        val (base,token) = grant ?: return
        val src = model
        val art = cover
        if (busy || (upload && (device.isEmpty() || (!retune && src == null)))) return
        if (retune && (!supportsMotion || !hasArtwork)) return
        val settings = if (supportsMotion) motionCsv(profile, gain, strength, flags) else null
        busy = true
        notice = if (upload) "正在生成圆屏形象…" else "核对设备中…"
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    fun read(uri: Uri, limit: Long): ByteArray {
                        requireNotNull(ctx.contentResolver.openAssetFileDescriptor(uri,"r")).use { fd ->
                            require(fd.length in 1L..limit)
                            val bytes = ByteArray(fd.length.toInt())
                            java.io.DataInputStream(fd.createInputStream()).use { it.readFully(bytes) }
                            return bytes
                        }
                    }
                    val req = Request.Builder().header("Authorization","Bearer $token")
                    if (upload && settings != null) req.header("X-Aris-Rig", settings)
                    if (retune) {
                        req.url("$base/motion").header("X-Transport","wifi")
                            .post(ByteArray(0).toRequestBody("application/octet-stream".toMediaType()))
                    } else if (upload) {
                        val raw = read(requireNotNull(src), 40L*1024*1024)
                        require(raw.size <= 32*1024*1024 ||
                            raw.copyOfRange(0,4).contentEquals("glTF".toByteArray()))
                        val extra = art?.takeUnless { raw.first() == 0x89.toByte() || raw.first() == 0xff.toByte() }?.let { read(it,4L*1024*1024) }
                        val packet = if (extra == null) raw else raw + extra
                        req.url("$base/avatar").header("X-Model-Bytes",raw.size.toString())
                            .header("X-Transport","wifi")
                            .post(packet.toRequestBody("application/octet-stream".toMediaType()))
                    } else req.url("$base/target")
                    client.newCall(req.build()).execute().use { response ->
                        require(response.isSuccessful)
                        JSONObject(response.peekBody(4096L).string())
                    }
                }
                device = result.getString("id")
                notice = if (upload) {
                    link = ""
                    model = null
                    cover = null
                    "$device · v" + result.getInt("rev") + " 已排队，请刷新并核对显示回执"
                } else {
                    supportsMotion = result.optBoolean("rig", false)
                    hasArtwork = result.optInt("rev", 0) > 0
                    val pose = result.optJSONArray("settings")
                    profile = (pose?.optInt(0, 0) ?: 0).coerceIn(0, 3)
                    gain = (pose?.optInt(1, 68) ?: 68).coerceIn(0, 100)
                    strength = (pose?.optInt(2, 70) ?: 70).coerceIn(0, 100)
                    flags = (pose?.optInt(3, 15) ?: 15).coerceIn(0, 15)
                    "请确认目标是 $device"
                }
            } catch (_: Exception) {
                notice = "未确认。核对链接时效、网络、模型和预览图。请使用有明确大小的本地文件。"
                device = ""
            } finally { busy = false }
        }
    }

    GroupCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Aris · 圆屏形象",color=colors.ink)
            Text("从电脑设备中心复制专属链接。仅使用自己的私有云。链接可读取当前圆屏画面。图片或模型会存入该云，圆屏使用图片或模型封面。",color=colors.ink3)
            OutlinedTextField(value=link,onValueChange={link=it.trim();device="";notice="";model=null;cover=null},
                label={Text("5 分钟上传链接")},enabled=!busy,singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password),
                visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
            grant?.let { Text("目标站点  "+it.first.removeSuffix("/v1"),color=colors.ink) }
            Button(onClick={execute(false)},enabled=!busy && grant!=null) { Text("核对目标设备") }
            if (grant!=null && device.isNotEmpty()) {
                Text("目标设备 · $device", color = colors.ink)
                if (supportsMotion) {
                    Text("动作模板 · 跟随圆屏扬声器", color = colors.ink)
                    listOf("静态", "人形", "猫伙伴", "机器人").chunked(2).forEachIndexed { row, names ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            names.forEachIndexed { col, label ->
                                val index = row * 2 + col
                                FilterChip(selected = profile == index, enabled = !busy,
                                    onClick = { profile = index }, label = { Text(label) },
                                    modifier = Modifier.weight(1f))
                            }
                        }
                    }
                    if (profile > 0) {
                        Text("口型灵敏度  $gain", color = colors.ink)
                        Slider(value = gain.toFloat(), onValueChange = { gain = it.toInt() },
                            valueRange = 0f..100f, enabled = !busy)
                        Text("动作幅度  $strength", color = colors.ink)
                        Slider(value = strength.toFloat(), onValueChange = { strength = it.toInt() },
                            valueRange = 0f..100f, enabled = !busy)
                        listOf("自动眨眼", "呼吸起伏", "跟随口型", "重音点头").forEachIndexed { i, label ->
                            val bit = 1 shl i
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text(label, modifier = Modifier.weight(1f), color = colors.ink)
                                Switch(checked = (flags and bit) != 0, enabled = !busy,
                                    onCheckedChange = { flags = flags xor bit })
                            }
                        }
                    }
                    Text("切换模板或上传新图会使用默认五官位置。精细校准请用动态工作室。", color = colors.ink3)
                    if (hasArtwork && model == null) {
                        Button(onClick = { execute(true, retune = true) }, enabled = !busy) {
                            Text("仅更新当前形象动作 · Wi-Fi")
                        }
                    }
                    OutlinedButton(enabled = !busy, onClick = {
                        val url = grant.first.removeSuffix("/v1") + "/motion#" + grant.second
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addCategory(Intent.CATEGORY_BROWSABLE)) }.onFailure { notice = "请使用支持的浏览器" }
                    }) { Text("角色库 · LAAP Cat / 单图校准 / 蓝牙") }
                } else Text("此设备尚未上报动作能力，仅支持静态封面。", color = colors.ink3)
                OutlinedButton(onClick={filePicker.launch(arrayOf("*/*"))},enabled=!busy) {
                    Text(if(model==null)"选择 PNG / JPG / VRM / Live2D ZIP" else "已选文件 · 重选")
                }
                if (model != null) OutlinedButton(onClick={coverPicker.launch(arrayOf("image/png","image/jpeg"))},enabled=!busy) {
                    Text(if(cover==null)"为 VRM / ZIP 另选封面（可选）" else "已选封面 · 重选")
                }
                Button(onClick={execute(true)},enabled=!busy && model!=null) { Text("上传并通过 Wi-Fi 同步") }
                TextButton(enabled=!busy,onClick={
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(grant.first.removeSuffix("/v1")+"/avatar#"+grant.second))
                        .addCategory(Intent.CATEGORY_BROWSABLE)) }.onFailure { notice="请在 Chrome 打开链接" }
                }) { Text("蓝牙直传 · 在支持的浏览器中选择文件") }
            }
            Text(notice,color=colors.ink3)
        }
    }
}
