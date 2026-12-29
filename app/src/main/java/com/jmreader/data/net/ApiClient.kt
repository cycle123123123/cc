package com.jmreader.data.net

import com.jmreader.data.model.JmException

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
/**
 * 请求执行层：线路就绪 → 会话检查 → 签名请求 → 鉴权/线路失效重试 → 反序列化。
 *
 * 既实现 [ApiFetcher]（只读接口用），也提供登录后写接口的两个样板方法。
 */
internal class ApiClient(
    private val hosts: HostManager,
    private val session: SessionManager,
    private val jmHttp: JmHttp,
    private val json: Json,
) : ApiFetcher {

    override suspend fun <T> fetch(
        path: String,
        params: Map<String, String>,
        deserializer: DeserializationStrategy<T>,
    ): T = fetchForSession(session.generation(), path, params, deserializer)

    private suspend fun <T> fetchForSession(
        token: Any, path: String, params: Map<String, String>, deserializer: DeserializationStrategy<T>,
    ): T = withContext(Dispatchers.IO) {
        hosts.ensureReady()
        val request = session.prepare(token)
        val base = hosts.apiBase ?: throw JmException.Network("線路未就緒")
        val body = try {
            jmHttp.get(base, path, params, request.headers)
        } catch (e: JmException.Auth) {
            // token 失效：用记住的密码重登一次再重试
            jmHttp.get(base, path, params, session.prepare(token, rejected = request).headers)
        } catch (e: JmException.Network) {
            // 缓存线路失效：重新发现一次再重试
            val fresh = hosts.recoverBase(base)
            if (fresh != null && fresh != base) jmHttp.get(fresh, path, params, session.prepare(token).headers) else throw e
        }
        session.check(token)
        try {
            json.decodeFromString(deserializer, body)
        } catch (t: Exception) {
            throw JmException.Parse(t)
        }
    }

    // 非幂等写只预先续登，不能在收到失败响应后自动重放。
    private suspend fun <T> write(
        token: Any, send: suspend (String, AuthHeaders) -> T,
    ): T = withContext(Dispatchers.IO) {
        hosts.ensureReady()
        val request = session.prepare(token, write = true)
        val base = hosts.apiBase ?: throw JmException.Network("線路未就緒")
        send(base, request.headers).also { session.check(token) }
    }

    suspend fun authedForm(path: String, form: Map<String, String>): String =
        write(session.generation()) { base, auth -> jmHttp.post(base, path, form, auth) }

    suspend fun authedFormRaw(path: String, form: Map<String, String>): Boolean =
        write(session.generation()) { base, auth -> jmHttp.postRaw(base, path, form, auth) }
}
