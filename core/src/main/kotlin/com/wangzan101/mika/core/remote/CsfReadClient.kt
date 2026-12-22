package com.wangzan101.mika.core.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Explicit TLS read-only transport. Device-scoped token comes from trusted pairing,
 * not the broad MCP token. No automatic reconnect/dispatch or local memory import. */
class CsfReadClient(baseUrl: String, private val token: String) {
    private val base = baseUrl.toHttpUrl().also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
            it.encodedPath == "/" && it.query == null && it.fragment == null)
    }
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS).build()

    suspend fun read(cursor: CsfCursor, limit: Int = 32): Pair<CsfCursor, CsfPage> = withContext(Dispatchers.IO) {
        require(limit in 1..64 && token.length >= 32 && token.all { it.code in 33..126 })
        val body = buildJsonObject {
            put("epoch", cursor.epoch)
            put("after_seq", cursor.seq)
            put("limit", limit)
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url(base.newBuilder().addPathSegments("v1/csf/read").build())
            .header("Authorization", "Bearer " + token).post(body).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("CSF read unavailable")
            val source = r.body?.source() ?: throw IOException("CSF response missing")
            if (source.request(262145)) throw IOException("CSF response too large")
            val page = CsfProjection.decode(source.readUtf8())
            CsfProjection.accept(cursor, page) to page
        }
    }
}
