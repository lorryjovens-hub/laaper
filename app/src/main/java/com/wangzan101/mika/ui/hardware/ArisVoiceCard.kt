package com.wangzan101.mika.ui.hardware

import android.Manifest
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun decodePhoto(bytes: ByteArray): Bitmap {
    val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes,0,bytes.size,opt)
    require(opt.outWidth in 1..8192 && opt.outHeight in 1..8192)
    while (maxOf(opt.outWidth,opt.outHeight)/opt.inSampleSize>800) opt.inSampleSize *= 2
    opt.inJustDecodeBounds = false
    return requireNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size,opt))
}

private fun preparePhoto(ctx: android.content.Context, uri: android.net.Uri): ByteArray {
    val bytes = requireNotNull(ctx.contentResolver.openInputStream(uri)).use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            require(out.size()+n <= 8*1024*1024)
            out.write(buf,0,n)
        }
        out.toByteArray()
    }
    val image = decodePhoto(bytes)
    val scale = minOf(1.0, 400.0 / maxOf(image.width,image.height))
    val frame = Bitmap.createScaledBitmap(image,maxOf(1,(image.width*scale).toInt()),
        maxOf(1,(image.height*scale).toInt()),true)
    for (q in listOf(74,55,36)) {
        val out = ByteArrayOutputStream()
        check(frame.compress(Bitmap.CompressFormat.JPEG,q,out))
        if (out.size()<=49152) return out.toByteArray()
    }
    error("frame budget")
}

@Composable
internal fun ArisVoiceCard() {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val main = remember { Handler(Looper.getMainLooper()) }
    val prefs = remember { ctx.getSharedPreferences("aris_voice", 0) }
    var url by remember { mutableStateOf(prefs.getString("host","") ?: "") }
    var phone by remember { mutableStateOf<Enrollment?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var photo by remember { mutableStateOf<ByteArray?>(null) }
    var shown by remember { mutableStateOf<Bitmap?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && uri.scheme == "content") scope.launch {
            busy = true
            try {
                photo = withContext(Dispatchers.IO) { preparePhoto(ctx,uri) }
                message = "已选图片，通话时可手动发送"
            } catch (_: Exception) { message = "无法读取图片，请选择 8 MB 以内的小图" }
            finally { busy = false }
        }
    }
    var call by remember { mutableStateOf<ArisVoice?>(null) }
    var pending by remember { mutableStateOf<VoiceIdentity?>(null) }
    val origin = voiceOrigin(url)

    fun finish() {
        pending = null
        call?.close()
        shown = null
        photo = null
        call = null
        message = "麦克风已关闭"
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) finish()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); finish() }
    }
    fun connect(device: VoiceIdentity) {
        if (device !== phone?.device || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
            call != null) return
        val voice = ArisVoice(ctx, device, image = { sender, bytes ->
            scope.launch {
                val preview = withContext(Dispatchers.Default) { runCatching { decodePhoto(bytes) }.getOrNull() }
                if (sender === call && preview != null) shown = preview
            }
        }) { sender, note, ended ->
            main.post {
                if (sender === call) {
                    message = note
                    if (ended) { call = null; shown = null; photo = null }
                }
            }
        }
        call = voice
        message = "正在呼叫 Aris…"
        try { voice.start() } catch (_: Exception) { voice.close("无法连接，请检查站点") }
    }
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val device = pending
        pending = null
        if (granted && device != null) connect(device)
        else if (!granted) message = "需要麦克风权限才能通话"
    }
    var firmware by remember { mutableStateOf(false) }
    var meow by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF102338), contentColor = Color(0xFFE4F1FF))) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val accent = Color(0xFF99F1E1)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { firmware=false }) { Text("Aris 实时通话",color=if (!firmware) accent else Color.White) }
                TextButton(enabled = call==null, onClick = { firmware=true }) { Text("固件中心",color=if (firmware) accent else Color.White) }
            }
            if (firmware) {
                Row {
                    TextButton(onClick={meow=false}) { Text("标准圆屏",color=if (!meow) accent else Color.White) }
                    TextButton(onClick={meow=true}) { Text("喵伴 SD",color=if (meow) accent else Color.White) }
                }
                Text(if(meow) "Wi-Fi · 蓝牙 · SD 卡。请核对主板版本和卡槽接线。"
                    else "ESP32-S3 N16R8 · GC9A01 240×240。请核对引脚和音频配置。")
                Text("两个型号的固件不能混刷。官网显示可用版本和校验值。",style=MaterialTheme.typography.bodySmall)
                Button(onClick={
                    val sku = if(meow) "meow-sd" else "aris-round"
                    val link = android.net.Uri.parse("https://laap.cn/firmware/index.html?board=" + sku)
                    try { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,link)) }
                    catch (_: android.content.ActivityNotFoundException) { message = "没有可用浏览器" }
                }) { Text("查看官网固件") }
                if (message=="没有可用浏览器") Text(message)
                return@Column
            }
            if (call == null) {
                TextButton(enabled = !busy && pending == null, onClick = {
                    photo = null
                    picker.launch("image/*")
                }) { Text(if (photo==null) "通话前选图 · 可选" else "重新选图", color = accent) }
                Text("在电脑的设备中心配对手机，选择这台手机并连接。通话音频经私有云转至电脑设置的云端语音服务。",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = url, onValueChange = { url = it.trim(); phone = null; photo = null; message = "" },
                    enabled = !busy && pending == null, singleLine = true, label = { Text("私有云 HTTPS 根地址") },
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White, focusedLabelColor = accent,
                        unfocusedLabelColor = Color(0xFFA8BED7), cursorColor = accent, focusedBorderColor = accent))
                phone?.let { result ->
                    Text(result.device.id, style = MaterialTheme.typography.bodySmall)
                    if (!result.paired) Text("配对码  " + result.code + "  ·  5 分钟有效", color = accent)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !busy && origin != null && pending == null, onClick = {
                        val host = origin ?: return@TextButton
                        busy = true
                        message = "正在核对手机…"
                        phone = null
                        scope.launch {
                            try {
                                val verified = withContext(Dispatchers.IO) { registerPhone(ctx.applicationContext, host) }
                                phone = verified
                                prefs.edit().putString("host",host).apply()
                                message = if (verified.paired) "配对已确认，请在电脑上连接后开始通话"
                                    else "在电脑输入配对码后，点击「核对配对」"
                            } catch (_: Exception) { message = "登记失败，请检查站点或网络" }
                            finally { busy = false }
                        }
                    }) { Text(if (phone == null) "登记手机" else "核对配对", color = accent) }
                    Button(enabled = !busy && phone?.paired == true && pending == null, onClick = {
                        val device = phone?.device ?: return@Button
                        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED) connect(device)
                        else { pending = device; mic.launch(Manifest.permission.RECORD_AUDIO) }
                    }) { Text("开始通话") }
                }
            } else {
                shown?.let { Image(it.asImageBitmap(),"电脑分享的图片",Modifier.fillMaxWidth().height(152.dp)) }
                photo?.let { frame ->
                    val preview = remember(frame) { decodePhoto(frame) }
                    Image(preview.asImageBitmap(),"准备发送的图片", Modifier.fillMaxWidth().height(112.dp))
                    TextButton(onClick = {
                        if (call?.sendPhoto(frame)==true) {
                            photo = null
                            message = "图片已提交，未核验对端显示"
                        } else message = "当前无法发送，请检查对端版本和连接"
                    }) { Text("将此图发给电脑",color = accent) }
                }
                Text("退出本页或切到后台会挂断。电脑控制权限由桌面端单独授予。", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { call?.interrupt() }) { Text("打断") }
                    Button(onClick = { finish() }, colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF922F4D), contentColor = Color.White)) { Text("挂断") }
                }
            }
            if (message.isNotEmpty()) Text(message, color = accent)
        }
    }
}
