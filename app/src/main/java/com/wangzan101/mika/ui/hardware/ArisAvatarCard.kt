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
    var model by remember { mutableStateOf<Uri?>(null) }
    var cover by remember { mutableStateOf<Uri?>(null) }
    val filePicker = rememberLauncherForActivityResult(OpenDocument()) { model = it }
    val coverPicker = rememberLauncherForActivityResult(OpenDocument()) { cover = it }
    val grant = avatarGrant(link)
    fun execute(upload: Boolean) {
        val (base,token) = grant ?: return
        val src = model
        val art = cover
        if (busy || (upload && (src == null || device.isEmpty()))) return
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
                    if (upload) {
                        val raw = read(requireNotNull(src), 32L*1024*1024)
                        val extra = art?.let { read(it,4L*1024*1024) }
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
                } else "请确认目标是 $device"
            } catch (_: Exception) {
                notice = "未确认。核对链接时效、网络、模型和预览图。请使用有明确大小的本地文件。"
                device = ""
            } finally { busy = false }
        }
    }

    GroupCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Aris · 圆屏形象",color=colors.ink)
            Text("从电脑设备中心复制专属链接。仅使用自己的私有云。原模型存入该云，S3 显示静态封面。",color=colors.ink3)
            OutlinedTextField(value=link,onValueChange={link=it.trim();device="";notice=""},
                label={Text("5 分钟上传链接")},enabled=!busy,singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password),
                visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
            grant?.let { Text("目标站点  "+it.first.removeSuffix("/v1"),color=colors.ink) }
            Button(onClick={execute(false)},enabled=!busy && grant!=null) { Text("核对目标设备") }
            if (grant!=null && device.isNotEmpty()) {
                OutlinedButton(onClick={filePicker.launch(arrayOf("*/*"))},enabled=!busy) {
                    Text(if(model==null)"选择 VRM 或 Live2D ZIP" else "已选模型 · 重选")
                }
                OutlinedButton(onClick={coverPicker.launch(arrayOf("image/png","image/jpeg"))},enabled=!busy) {
                    Text(if(cover==null)"另选封面（可选）" else "已选封面 · 重选")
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
