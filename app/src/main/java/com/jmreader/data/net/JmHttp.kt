package com.jmreader.data.net

import com.jmreader.core.JmConfig
import com.jmreader.core.JmCrypto
import com.jmreader.core.awaitResponse
import okhttp3.FormBody
import okhttp3.RequestBody
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.jmreader.data.model.JmException

import java.net.URLEncoder

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
/**
 * 无状态的信封层：拼 query、加签名头、发请求、AES 解密、统一抛 [JmException]。
 *
 * 从 [JmRepository] 拆出来，仓库只负责「用哪条线路、要不要重试、怎么缓存」。
 */
internal class JmHttp(
    val client: OkHttpClient,
    private val json: Json,
) {

    // 认证请求不能跟随重定向把 Cookie 带到别处。写请求也禁止传输层自动重试。
    private val api = client.newBuilder().followRedirects(false).build()
    private val writes = api.newBuilder().retryOnConnectionFailure(false).build()

    suspend fun get(base: String, path: String, params: Map<String, String>, auth: AuthHeaders = AuthHeaders()): String {
        val ts = System.currentTimeMillis() / 1000
        val query = (params + ("lang" to JmConfig.DEFAULT_LANG)).entries.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, "UTF-8")}"
        }
        val request = Request.Builder()
            .url(base + path + "?" + query)
            .get()
            .withCommonHeaders(ts, auth)
            .build()
        return execute(request, ts)
    }

    suspend fun post(base: String, path: String, form: Map<String, String>, auth: AuthHeaders = AuthHeaders()): String {
        val ts = System.currentTimeMillis() / 1000
        val request = Request.Builder()
            .url(base + path + "?lang=" + JmConfig.DEFAULT_LANG)
            .post(formBody(form))
            .withCommonHeaders(ts, auth)
            .build()
        return execute(request, ts)
    }

    /** 有些接口返回空 body（例如 comment_vote），只判断 HTTP 状态。 */
    suspend fun postRaw(base: String, path: String, form: Map<String, String>, auth: AuthHeaders): Boolean {
        val ts = System.currentTimeMillis() / 1000
        val request = Request.Builder()
            .url(base + path + "?lang=" + JmConfig.DEFAULT_LANG)
            .post(formBody(form))
            .withCommonHeaders(ts, auth)
            .build()
        writes.newCall(request).awaitNetwork().use { response ->
            if (response.code == 401) throw JmException.Auth()
            if (!response.isSuccessful) throw JmException.Network("HTTP ${response.code}")
            return true
        }
    }

    /** 拉图片原始字节（不做信封解密）。 */
    suspend fun bytes(url: String): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("Referer", JmConfig.WEB_REFERER)
            .header("User-Agent", JmConfig.USER_AGENT)
            .build()
        client.newCall(request).awaitNetwork().use { response ->
            if (response.code == 401) throw JmException.Auth()
            if (!response.isSuccessful) throw JmException.Network("HTTP ${response.code}")
            return readBody { response.body?.bytes() } ?: throw JmException.Network("響應為空")
        }
    }

    private fun formBody(form: Map<String, String>): RequestBody {
        val body = if (form.isEmpty()) FormBody.Builder().build() else
        MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .apply { form.forEach { (key, value) -> addFormDataPart(key, value) } }
            .build()

        // 即使服务器返回 Retry-After: 0，也不能重放切换收藏等非幂等操作。
        return object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }
    }

    private fun Request.Builder.withCommonHeaders(ts: Long, auth: AuthHeaders): Request.Builder {
        header("Token", JmCrypto.token(ts))
        header("Tokenparam", JmCrypto.tokenParam(ts))
        header("Accept", "application/json")
        header("Referer", JmConfig.WEB_REFERER)
        header("User-Agent", JmConfig.USER_AGENT)
        auth.jwt?.let { header("Authorization", "Bearer $it") }
        auth.session?.let { header("Cookie", "AVS=$it") }
        return this
    }

    private suspend fun execute(request: Request, ts: Long): String {
        (if (request.method == "POST") writes else api).newCall(request).awaitNetwork().use { response ->
            if (response.code == 401) throw JmException.Auth()
            if (!response.isSuccessful) throw JmException.Network("HTTP ${response.code}")

            val body = readBody { response.body?.string().orEmpty() }
            val envelope = try {
                json.parseToJsonElement(body).jsonObject
            } catch (t: Exception) {
                throw JmException.Parse(t)
            }
            val code = envelope["code"]?.jsonPrimitive?.intOrNull ?: -1
            if (code != 200) throw JmException.Api(code, "接口返回 code=$code")
            val data = envelope["data"]?.jsonPrimitive?.contentOrNull
                ?: throw JmException.Parse()
            return try {
                JmCrypto.decryptPayload(data, ts)
            } catch (t: Exception) {
                throw JmException.Decrypt(t)
            }
        }
    }
}

/**
 * 把 IO 异常统一成 [JmException.Network]：
 * 界面不会再出现 `Unable to resolve host ...` 这种英文原文，失败也能触发换线路重试。
 */
private suspend fun okhttp3.Call.awaitNetwork(): okhttp3.Response =
    try {
        awaitResponse()
    } catch (e: java.io.IOException) {
        currentCoroutineContext().ensureActive()
        throw JmException.Network(e.message ?: "網路不可用", e)
    }

internal class AuthHeaders(val jwt: String? = null, val session: String? = null)

private suspend inline fun <T> readBody(block: () -> T): T = try {
    block()
} catch (e: java.io.IOException) {
    currentCoroutineContext().ensureActive()
    throw JmException.Network("讀取回應失敗", e)
}
