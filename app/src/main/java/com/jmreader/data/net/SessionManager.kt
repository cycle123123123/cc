package com.jmreader.data.net

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.local.AuthStore
import com.jmreader.data.local.SecureStore
import com.jmreader.data.model.JmException
import com.jmreader.data.model.Member
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json

/** 只在身份切换与提交时持锁。等待者取消不影响同一代的其他请求。 */
internal class LoginGate(private val scope: CoroutineScope) {
    private var epoch = Any()
    private var refresh: Deferred<Boolean>? = null
    private var signingIn = false
    private var revision = 0L

    @Synchronized fun generation(): Any = epoch
    @Synchronized fun revision(): Long = revision

    @Synchronized
    fun switch(login: Boolean, change: () -> Unit = {}): Any {
        epoch = Any()
        signingIn = login
        refresh?.cancel()
        refresh = null
        change()
        return epoch
    }

    @Synchronized
    fun finish(token: Any, commit: (() -> Unit)? = null) {
        if (epoch !== token) return
        signingIn = false
        if (commit != null) switch(false, commit)
    }

    @Synchronized
    fun check(token: Any) {
        if (epoch !== token) throw CancellationException("帳號已切換")
    }

    suspend fun renew(token: Any, at: Long, request: suspend () -> (() -> Unit)?): Boolean {
        val task = synchronized(this) {
            check(token)
            if (signingIn) return false
            if (revision != at) return true
            refresh?.takeUnless { it.isCompleted } ?: scope.async(start = CoroutineStart.LAZY) {
                val commit = request() ?: return@async false
                synchronized(this@LoginGate) {
                    ensureActive()
                    check(token)
                    commit()
                    revision++
                }
                true
            }.also { refresh = it }
        }
        return task.await()
    }
}

internal class SessionManager(
    private val auth: AuthStore,
    private val json: Json,
    private val jmHttp: JmHttp,
    private val ensureReady: suspend () -> Unit,
    private val base: () -> String?,
) {
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = LoginGate(sessionScope)
    fun generation() = gate.generation()
    fun check(token: Any) = gate.check(token)

    suspend fun login(username: String, password: String, remember: Boolean = true): Member {
        val token = gate.switch(true)
        try {
            return withContext(Dispatchers.IO) {
                val member = requestLogin(username, password)
                val saved = if (remember) SecureStore.encrypt(password)?.let { username to it } else null
                ensureActive()
                synchronized(gate) {
                    gate.check(token)
                    gate.finish(token) { auth.save(member, explicit = true, saved = saved) }
                }
                member
            }
        } finally {
            gate.finish(token)
        }
    }

    suspend fun logout() {
        val previous = synchronized(gate) {
            val snapshot = snapshot()
            gate.switch(false) { auth.clearAll() }
            snapshot
        }
        // 清空会员会立刻销毁书库组合，远端退出不能由该组合的生命周期持有。
        if (previous.jwt != null || previous.session != null) sessionScope.async {
            runCatchingCancellable {
                ensureReady()
                base()?.let { jmHttp.postRaw(it, "logout", emptyMap(), previous) }
            }
        }.await()
    }

    private fun snapshot() = synchronized(auth) { AuthHeaders(auth.jwt, auth.session) }

    private suspend fun requestLogin(username: String, password: String): Member {
        ensureReady()
        val url = base() ?: throw JmException.Network("線路未就緒")
        val body = jmHttp.post(url, "login", mapOf("username" to username, "password" to password))
        return try {
            json.decodeFromString(Member.serializer(), body).also {
                require(it.uid.isNotBlank() && it.jwttoken.isNotBlank())
            }
        } catch (e: Exception) {
            throw JmException.Parse(e)
        }
    }

    class Request(val headers: AuthHeaders, val revision: Long)

    suspend fun prepare(token: Any, rejected: Request? = null, write: Boolean = false): Request {
        val at = rejected?.revision ?: gate.revision()
        if (rejected != null || (!auth.isValid && auth.hasCredentials)) {
            val ok = gate.renew(token, at) {
                val credentials = auth.credentials() ?: return@renew null
                gate.check(token)
                val member = try {
                    requestLogin(credentials.username, credentials.password)
                } catch (e: JmException.Network) {
                    throw e
                } catch (_: JmException) {
                    return@renew null
                }
                if (member.uid != credentials.uid) return@renew null
                return@renew { auth.save(member) }
            }
            if (!ok && (write || rejected != null || auth.member.value != null)) throw JmException.Auth()
        }
        return synchronized(gate) {
            gate.check(token)
            val headers = snapshot()
            if (write && headers.jwt == null) throw JmException.Auth()
            Request(headers, gate.revision())
        }
    }
}
