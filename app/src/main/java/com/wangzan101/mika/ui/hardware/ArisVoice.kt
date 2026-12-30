package com.wangzan101.mika.ui.hardware

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal fun voiceOrigin(raw: String): String? {
    val text = raw.trim()
    val url = text.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.query != null || url.fragment != null || url.encodedPath != "/" ||
        text.removeSuffix("/") != url.toString().removeSuffix("/")) return null
    return url.toString().removeSuffix("/")
}

private val network by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS).pingInterval(12, TimeUnit.SECONDS).build()
}

internal class VoiceIdentity(val base: String, val id: String, val secret: String)
internal class Enrollment(val device: VoiceIdentity, val code: String, val paired: Boolean)

private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }

@Synchronized
internal fun registerPhone(ctx: Context, base: String): Enrollment {
    require(voiceOrigin(base) == base)
    val site = MessageDigest.getInstance("SHA-256").digest(base.toByteArray()).hex()
    val file = File(ctx.noBackupFilesDir, "aris-call-" + site)
    if (!file.exists()) {
        val rng = SecureRandom()
        val tmp = File.createTempFile("voice", ".tmp", ctx.noBackupFilesDir)
        try {
            tmp.writeText(ByteArray(12).also(rng::nextBytes).hex() + "\n" +
                ByteArray(32).also(rng::nextBytes).hex())
            check(tmp.renameTo(file))
        } finally { tmp.delete() }
    }
    val (suffix, secret) = file.readLines()
    require(suffix.matches(Regex("[0-9a-f]{24}")) && secret.matches(Regex("[0-9a-f]{64}")))
    val device = VoiceIdentity(base, "phone-" + suffix, secret)
    val request = Request.Builder().url(base + "/v1/register").header("Device-Id", device.id)
        .header("Device-Type", "phone").header("X-Laap-Key", secret)
        .post(ByteArray(0).toRequestBody()).build()
    network.newCall(request).execute().use {
        check(it.isSuccessful)
        val obj = JSONObject(it.peekBody(2048).string())
        check(obj.getString("id") == device.id)
        val paired = obj.getBoolean("paired")
        val code = obj.getString("code")
        check(if (paired) code.isEmpty() else code.matches(Regex("[0-9]{6}")))
        return Enrollment(device, code, paired)
    }
}

/** The queue is consumed on the playback thread. A flush invalidates even a partially written frame. */
internal class AudioQueue {
    class Block(val generation: Long, val data: ByteArray)
    private val packets = ArrayBlockingQueue<Block>(16)
    @Volatile private var generation = 0L
    private var receiving = false

    @Synchronized fun start() { receiving = true }
    @Synchronized fun end() { receiving = false }
    @Synchronized fun clear() { receiving = false; generation++; packets.clear() }
    @Synchronized fun push(data: ByteArray): Boolean {
        if (!receiving) return true
        return data.size == 960 && packets.offer(Block(generation, data))
    }
    fun poll(): Block? = packets.poll(40, TimeUnit.MILLISECONDS)
    fun valid(block: Block) = block.generation == generation
}

internal class ArisVoice(
    ctx: Context, private val identity: VoiceIdentity,
    private val image: (ArisVoice, ByteArray) -> Unit,
    private val update: (ArisVoice, String, Boolean) -> Unit
) : WebSocketListener() {
    private val context = ctx.applicationContext
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener {
            if (it < 0) close("其他应用需要使用音频，已挂断")
        }.build()
    private val finished = AtomicBoolean()
    private val queue = AudioQueue()
    private val lock = Any()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var session = ""
    @Volatile private var images = false
    private var received = 0
    private var sent = 0
    private var lastShare = 0L
    @Synchronized fun sendPhoto(bytes: ByteArray): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!images || finished.get() || bytes.size !in 1..49152 || now-lastShare<1000) return false
        lastShare = now
        return ws?.send(JSONObject().put("type","jpeg").put("session_id",session).put("seq",++sent)
            .put("data",bytes.toByteString().base64()).toString()) == true
    }
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private var echo: AcousticEchoCanceler? = null
    private var hasFocus = false

    fun start() {
        require(voiceOrigin(identity.base) == identity.base)
        val req = Request.Builder().url(identity.base + "/v1/call")
            .header("Device-Id", identity.id).header("Authorization", "Bearer " + identity.secret).build()
        ws = network.newWebSocket(req, this)
        if (finished.get()) ws?.cancel()
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (finished.get()) { webSocket.cancel(); return }
        val params = JSONObject().put("format","pcm_s16le").put("frame_duration",20)
            .put("sample_rate",16000).put("channels",1)
        if (!webSocket.send(JSONObject().put("type","hello").put("jpeg",true).put("audio_params",params).toString()))
            close("无法开始通话")
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (finished.get()) return
        try {
            require(text.length <= 68000)
            val event = JSONObject(text)
            val sid = event.getString("session_id")
            if (session.isEmpty()) {
                val p = event.getJSONObject("audio_params")
                require(event.getString("type") == "hello" && sid.matches(Regex("[0-9a-f]{24}")) &&
                    p.getString("format") == "pcm_s16le" && p.getInt("sample_rate") == 24000 &&
                    p.getInt("channels") == 1 && p.getInt("frame_duration") == 20)
                session = sid
                images = event.optBoolean("jpeg",false)
                update(this, "正在连接电脑语音服务…", false)
                return
            }
            require(session == sid)
            when (event.getString("type")) {
                "jpeg" -> {
                    val n = event.getInt("seq")
                    if (!images || n <= received) return
                    val bytes = android.util.Base64.decode(event.getString("data"), android.util.Base64.NO_WRAP)
                    require(bytes.size in 1..49152)
                    received = n
                    image(this, bytes)
                }
                "tts" -> when (event.getString("state")) {
                    "start" -> { queue.start(); update(this, "Aris 正在说话 · 可以直接插话", false) }
                    "abort" -> { flush(); update(this, "已打断", false) }
                    "stop" -> queue.end()
                }
                "state" -> {
                    val state = event.getString("state")
                    if (state == "listening" && recorder == null) beginAudio(webSocket)
                    val label = when (state) {
                        "listening" -> "正在听 · 麦克风开启"
                        "thinking" -> "正在思考"
                        "working" -> "正在核对电脑操作"
                        "success" -> "电脑已核验操作结果"
                        "submitted" -> "请求已提交，结果未核验"
                        "failure" -> "未确认成功，请查看电脑回执"
                        "interrupted" -> "已打断 · 继续说"
                        else -> return
                    }
                    update(this, label, false)
                }
            }
        } catch (_: Exception) { close("请核对麦克风权限、音频设备和服务版本") }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (!finished.get() && (session.isEmpty() || bytes.size != 960 || !queue.push(bytes.toByteArray())))
            close("音频帧异常或播放积压，通话已停止")
    }

    private fun beginAudio(socket: WebSocket) = synchronized(lock) {
        if (finished.get() || recorder != null) return@synchronized
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        hasFocus = true
        val fmt = AudioFormat.ENCODING_PCM_16BIT
        val input = AudioFormat.CHANNEL_IN_MONO
        val output = AudioFormat.CHANNEL_OUT_MONO
        val minIn = AudioRecord.getMinBufferSize(16000, input, fmt)
        val minOut = AudioTrack.getMinBufferSize(24000, output, fmt)
        check(minIn > 0 && minOut > 0)
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, input, fmt,
            maxOf(minIn, 640 * 4))
        recorder = mic
        check(mic.state == AudioRecord.STATE_INITIALIZED)
        if (AcousticEchoCanceler.isAvailable()) {
            echo = runCatching { AcousticEchoCanceler.create(mic.audioSessionId) }.getOrNull()
            runCatching { echo?.enabled = true }
        }
        val player = AudioTrack.Builder().setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setEncoding(fmt)
                .setChannelMask(output).build()).setBufferSizeInBytes(maxOf(minOut, 960 * 3))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        track = player
        player.play()
        check(socket.send(JSONObject().put("type","listen").put("state","start")
            .put("session_id",session).toString()))
        mic.startRecording()
        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        worker("ArisMic") {
            val data = ByteArray(640)
            while (!finished.get()) {
                var n = 0
                while (n < data.size && !finished.get()) {
                    val got = mic.read(data, n, data.size - n, AudioRecord.READ_BLOCKING)
                    check(got > 0)
                    n += got
                }
                if (!finished.get()) check(socket.queueSize() < 640 * 15 && socket.send(data.toByteString()))
            }
        }
        worker("ArisSpeaker") {
            while (!finished.get()) {
                val block = queue.poll() ?: continue
                var pos = 0
                while (pos < block.data.size && !finished.get()) {
                    val n = synchronized(lock) {
                        if (finished.get() || !queue.valid(block)) -1 else
                            player.write(block.data, pos, block.data.size - pos, AudioTrack.WRITE_NON_BLOCKING)
                                .also { check(it >= 0) }
                    }
                    if (n < 0) break
                    if (n == 0) Thread.sleep(3) else pos += n
                }
            }
        }
    }

    private fun worker(name: String, task: () -> Unit) = thread(name = name, isDaemon = true) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); task() }
        catch (_: Exception) { close("录放音已停止，请检查设备或网络") }
    }

    private fun flush() = synchronized(lock) {
        queue.clear()
        track?.run { pause(); flush(); play() }
    }

    fun interrupt() {
        if (session.isEmpty() || finished.get()) return
        try {
            flush()
            check(ws?.send(JSONObject().put("type","abort").put("session_id",session).toString()) == true)
        } catch (_: Exception) { close("未收到连接确认，已停止") }
    }

    fun close(reason: String = "通话已结束") {
        if (!finished.compareAndSet(false, true)) return
        ws?.cancel()
        synchronized(lock) {
            queue.clear()
            runCatching { recorder?.stop() }
            runCatching { echo?.release() }
            runCatching { recorder?.release() }
            runCatching { track?.pause(); track?.flush() }
            runCatching { track?.release() }
            if (hasFocus) audio.abandonAudioFocusRequest(focus)
            recorder = null
            track = null
        }
        update(this, reason, true)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = close()
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = close()
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
        close(if (response?.code == 409) "请先在电脑上选择这台手机并连接" else "通话已断开，请重新连接")
}
