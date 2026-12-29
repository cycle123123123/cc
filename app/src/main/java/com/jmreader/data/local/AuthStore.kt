package com.jmreader.data.local

import android.content.Context
import android.util.Base64

import kotlinx.serialization.json.Json
import com.jmreader.data.model.Member

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
/**
 * 登录态存储。
 * - jwt / session：优先采用 JWT exp，无法解析时回退到 1 小时，过期后由 JmRepository 用记住的账号密码自动重新登录
 * - 密码用 Android Keystore 加密后保存，不落明文
 */
class AuthStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("jmreader_auth", Context.MODE_PRIVATE)

    private val _member = MutableStateFlow(loadMember())
    val member: StateFlow<Member?> = _member.asStateFlow()

    internal class AccountSession(val uid: String)

    @Volatile
    internal var accountSession: AccountSession? =
        _member.value?.uid?.takeIf(String::isNotBlank)?.let(::AccountSession)
        private set

    val isValid: Boolean
        get() = prefs.getLong(KEY_EXPIRY, 0) > System.currentTimeMillis() &&
            !prefs.getString(KEY_JWT, null).isNullOrBlank()

    val jwt: String? get() = if (isValid) prefs.getString(KEY_JWT, null) else null
    val session: String? get() = if (isValid) prefs.getString(KEY_SESSION, null) else null

    val hasCredentials: Boolean
        get() = !prefs.getString(KEY_USER, null).isNullOrBlank() &&
            !prefs.getString(KEY_PASS, null).isNullOrBlank()

    @Synchronized
    internal fun save(member: Member, explicit: Boolean = false, saved: Pair<String, String>? = null) {
        require(member.uid.isNotBlank() && member.uid.none { it == '/' || it.code == 92 || it.isISOControl() })
        val editor = prefs.edit()
        if (explicit) {
            if (saved == null) editor.remove(KEY_USER).remove(KEY_PASS).remove(KEY_OWNER)
            else editor.putString(KEY_USER, saved.first).putString(KEY_PASS, saved.second).putString(KEY_OWNER, member.uid)
        }
        editor
            .putString(KEY_JWT, member.jwttoken)
            .putString(KEY_SESSION, member.s)
            .putString(KEY_JSON, memberJson(member))
            .putLong(KEY_EXPIRY, expiryOf(member))
            .apply()
        val uid = member.uid.takeIf(String::isNotBlank)
        if (explicit || accountSession?.uid != uid) accountSession = uid?.let(::AccountSession)
        _member.value = member
    }

    /** JWT 自带 exp（实测约一年），优先用它；解析失败退回 1 小时。 */
    private fun expiryOf(member: Member): Long {
        val exp = runCatching {
            val payload = member.jwttoken.split(".").getOrNull(1) ?: return@runCatching null
            val decoded = String(
                Base64.decode(payload, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP),
                Charsets.UTF_8,
            )
            Regex("\"exp\"\\s*:\\s*(\\d+)").find(decoded)?.groupValues?.get(1)?.toLongOrNull()
        }.getOrNull()

        return if (exp != null && exp > 0) exp * 1000L - 60_000L else System.currentTimeMillis() + TOKEN_TTL_MS
    }

    @Synchronized
    internal fun updateFavoriteCount(owner: Any?, count: Int) {
        if (owner == null || owner !== accountSession) return
        val profile = _member.value ?: return
        val updated = profile.copy(totalFavorites = count.coerceAtLeast(0))
        prefs.edit().putString(KEY_JSON, memberJson(updated)).apply()
        _member.value = updated
    }

    internal class Credentials(val uid: String, val username: String, val password: String)

    internal fun credentials(): Credentials? {
        // 只在持锁时读取同一组字段。解密可能要等待系统服务，不能阻塞退出。
        val (owner, username, encrypted) = synchronized(this) {
            val uid = credentialOwner(
                prefs.getString(KEY_OWNER, null),
                prefs.getString(KEY_JSON, null),
            ) ?: return null
            val name = prefs.getString(KEY_USER, null) ?: return null
            val value = prefs.getString(KEY_PASS, null) ?: return null
            Triple(uid, name, value)
        }
        return Credentials(owner, username, SecureStore.decrypt(encrypted) ?: return null)
    }

    /** 只清 jwt，保留记住的账号密码（用于 token 过期后的自动登录）。 */
    @Synchronized
    internal fun clearMember(owner: Any?) {
        if (owner == null || owner !== accountSession) return
        prefs.edit()
            .remove(KEY_JWT)
            .remove(KEY_SESSION)
            .remove(KEY_JSON)
            .remove(KEY_EXPIRY)
            .apply()
        accountSession = null
        _member.value = null
    }

    /** 退出登录：jwt 和记住的密码都清掉。 */
    @Synchronized
    fun clearAll() {
        prefs.edit().clear().apply()
        accountSession = null
        _member.value = null
    }

    private fun loadMember(): Member? {
        val raw = prefs.getString(KEY_JSON, null) ?: return null
        if (prefs.getLong(KEY_EXPIRY, 0) <= System.currentTimeMillis()) return null

        val profile = decodeProfile(raw) ?: return null
        return profile.copy(
            s = prefs.getString(KEY_SESSION, "").orEmpty(),
            jwttoken = prefs.getString(KEY_JWT, "").orEmpty(),
        )
    }

    private companion object {
        const val KEY_JWT = "jwt"
        const val KEY_SESSION = "session"
        const val KEY_JSON = "member"
        const val KEY_EXPIRY = "expiry"
        const val KEY_OWNER = "saved_uid"
        const val KEY_USER = "saved_user"
        const val KEY_PASS = "saved_pass"
        const val TOKEN_TTL_MS = 60L * 60L * 1000L
    }
}

internal fun memberJson(member: Member): String =
    Json.encodeToString(Member.serializer(), member.copy(s = "", jwttoken = ""))

internal fun decodeProfile(raw: String): Member? = runCatching {
    if (raw.startsWith("{")) Json.decodeFromString(Member.serializer(), raw)
    else {
        // v1 字段未转义，拒绝无法确认身份的残缺记录。
        val parts = raw.split(';')
        require(parts.size == 5)
        val fields = parts.associate { it.substringBefore('=') to it.substringAfter('=') }
        require(fields.keys.containsAll(listOf("uid", "username", "email", "favorites", "level")))
        Member(
            uid = fields.getValue("uid"), username = fields.getValue("username"),
            email = fields.getValue("email"), totalFavorites = fields["favorites"]?.toIntOrNull() ?: 0,
            level = fields["level"]?.toIntOrNull() ?: 0,
        )
    }
}.getOrNull()?.takeIf { m -> m.uid.isNotBlank() && m.uid.none { it == '/' || it.code == 92 || it.isISOControl() } }

// 旧版本未单独存储 UID。即使 JWT 已过期，仍可用历史资料约束续登身份。
internal fun credentialOwner(savedUid: String?, profile: String?): String? {
    val profileUid = profile?.let { decodeProfile(it)?.uid ?: return null }
    if (savedUid != null && profileUid != null && savedUid != profileUid) return null
    return (savedUid ?: profileUid)?.takeIf { it.isNotBlank() }
}
