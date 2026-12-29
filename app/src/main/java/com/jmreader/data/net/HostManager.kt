package com.jmreader.data.net

import android.content.SharedPreferences
import com.jmreader.core.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.TimeUnit

import com.jmreader.core.JmConfig
import com.jmreader.core.JmCrypto
import com.jmreader.core.awaitResponse
import com.jmreader.data.JmRepository
import com.jmreader.data.model.AppSetting
import com.jmreader.data.model.JmException

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import okhttp3.OkHttpClient
import okhttp3.Request
/**
 * 线路（base url）与 `/setting` 元信息：发现、缓存、切换、失败后重发现。
 * 由 [com.jmreader.data.JmRepository] 持有，对外 API 仍由它转出，行为与拆分前一致。
 */
internal class HostManager(
    private val prefs: SharedPreferences,
    private val json: Json,
    private val http: OkHttpClient,
    private val hostBenchmark: HostBenchmark,
    private val jmHttp: JmHttp,
) {

    @Volatile
    var apiBase: String? = null
        private set

    @Volatile
    var imgBase: String = JmConfig.IMG_HOST_FALLBACK
        private set

    /** 线路发现/切换要串行，用 Mutex 而不是 @Synchronized（里面会挂起）。 */
    private val initMutex = Mutex()
    private var lastAttempt: Long? = null

    /** /setting 里的版本信息，用于协议更新提示。缓存 10 分钟。 */
    @Volatile
    private var cachedSetting: AppSetting? = null

    @Volatile
    private var cachedSettingAt: Long = 0L

    suspend fun settingInfo(force: Boolean = false): AppSetting = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = cachedSetting
        if (!force && cached != null && now - cachedSettingAt < SETTING_TTL_MS) return@withContext cached

        if (!force) {
            val raw = prefs.getString(KEY_SETTING_JSON, null)
            val at = prefs.getLong(KEY_SETTING_AT, 0)
            if (raw != null && now - at < SETTING_TTL_MS) {
                runCatching { json.decodeFromString(AppSetting.serializer(), raw) }.getOrNull()?.let {
                    cachedSetting = it
                    cachedSettingAt = at
                    imageOrigin(it.imgHost)?.let { origin -> imgBase = origin }
                    return@withContext it
                }
            }
        }

        ensureReady()
        val base = apiBase ?: throw JmException.Network("線路未就緒")
        val setting = json.decodeFromString(AppSetting.serializer(), jmHttp.get(base, "setting", emptyMap()))
        cachedSetting = setting
        cachedSettingAt = now
        imageOrigin(setting.imgHost)?.let { imgBase = it }
        prefs.edit()
            .putString(KEY_SETTING_JSON, json.encodeToString(AppSetting.serializer(), setting))
            .putLong(KEY_SETTING_AT, now)
            .apply()
        setting
    }

    /** 封面地址：接口只给 albumId，host 由当前 imgBase 决定。 */
    fun coverUrl(albumId: String, tall: Boolean = false): String {
        val suffix = if (tall) "_3x4" else ""
        return "$imgBase/media/albums/$albumId$suffix.jpg"
    }

    suspend fun ensureReady() {
        if (apiBase != null) return

        initMutex.withLock {
            if (apiBase != null) return

            // 有缓存线路就直接用，把「拉线路清单 + 探测 setting」留给真正的失败路径
            prefs.getString(KEY_API_BASE, null)?.let(::apiOrigin)?.let { origin ->
                val cached = "$origin/"
                apiBase = cached
                runCatching {
                    val raw = prefs.getString(KEY_SETTING_JSON, null) ?: return@runCatching
                    val setting = json.decodeFromString(AppSetting.serializer(), raw)
                    imageOrigin(setting.imgHost)?.let { imgBase = it }
                }
                return
            }

            rediscover()
        }
    }

    /** 并发探测可用线路，成功后写入缓存。 */
    suspend fun rediscover() {
        val candidates = LinkedHashSet<String>()
        collectNetworkHosts(candidates)
        JmConfig.BUILTIN_HOSTS.forEach { candidates.add("https://$it/") }

        val best = hostBenchmark.best(candidates) ?: throw JmException.Network("沒有可用線路")
        adopt(best)
    }

    fun adopt(probe: HostBenchmark.Probe) {
        val setting = probe.setting ?: return
        val origin = apiOrigin(probe.base) ?: return
        apiBase = "$origin/"
        imgBase = imageOrigin(setting.imgHost) ?: JmConfig.IMG_HOST_FALLBACK
        prefs.edit()
            .putString(KEY_API_BASE, probe.base)
            .putString(KEY_SETTING_JSON, json.encodeToString(AppSetting.serializer(), setting))
            .putLong(KEY_SETTING_AT, System.currentTimeMillis())
            .putLong(KEY_BENCH_AT, System.currentTimeMillis())
            .apply()
    }

    /**
     * 在后台重新测速并切到最快线路。默认 30 分钟内不重复测。
     * 之前缓存的那条线路可能刚好是最慢的（实测 8s vs 0.8s）。
     */
    suspend fun optimizeHost(force: Boolean = false) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(KEY_BENCH_AT, 0) < BENCH_TTL_MS) return@withContext
        val current = apiBase ?: return@withContext

        val candidates = LinkedHashSet<String>().apply {
            add(current)
            JmConfig.BUILTIN_HOSTS.forEach { add("https://$it/") }
        }
        val best = hostBenchmark.best(candidates) ?: return@withContext
        prefs.edit().putLong(KEY_BENCH_AT, now).apply()
        initMutex.withLock { if (apiBase == current && best.base != current) adopt(best) }
    }

    /** 请求失败时重新发现线路；返回新的 base 或 null。 */
    suspend fun recoverBase(failed: String): String? = initMutex.withLock {
        if (apiBase != failed) return@withLock apiBase
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastAttempt != null && now - lastAttempt!! < 5_000L) return@withLock apiBase
        runCatchingCancellable { rediscover() }
        lastAttempt = android.os.SystemClock.elapsedRealtime()
        apiBase
    }

    /** 拉取并解密线路清单。失败不影响后续兜底逻辑。 */
    private suspend fun collectNetworkHosts(target: MutableSet<String>) {
        // 各清单互为镜像。首个有效结果即取消其余请求，避免超时串联。
        val hosts = channelFlow<Set<String>> {
            for (url in JmConfig.SERVER_LIST_URLS) launch(Dispatchers.IO) {
                val found = linkedSetOf<String>()
                try {
                    val request = Request.Builder().url(url).build()
                    val call = http.newCall(request)
                    call.timeout().timeout(3, TimeUnit.SECONDS)
                    val raw = call.awaitResponse().use { it.body?.string().orEmpty() }
                    if (raw.isBlank()) return@launch

                    val root = json.parseToJsonElement(JmCrypto.decryptHostList(raw)).jsonObject
                    val list = root["jm3_Server"]?.jsonArray
                        ?: runCatching { root["Server"]?.jsonArray }.getOrNull()
                        ?: return@launch

                    for (element in list) {
                        val host = when (element) {
                            is JsonArray -> element.firstOrNull()?.jsonPrimitive?.contentOrNull
                            else -> runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
                        }
                        if (host != null && found.size < 16) apiOrigin("https://$host")?.let { found.add("$it/") }
                    }
                    if (found.isNotEmpty()) send(found)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 其余镜像或内置线路兜底
                }
            }
        }.firstOrNull()
        if (hosts != null) target.addAll(hosts)
    }

    companion object {
        private const val KEY_API_BASE = "api_base"
        private const val KEY_SETTING_JSON = "setting_json"
        private const val KEY_SETTING_AT = "setting_at"
        private const val KEY_BENCH_AT = "bench_at"
        private const val SETTING_TTL_MS = 10L * 60L * 1000L
        private const val BENCH_TTL_MS = 30L * 60L * 1000L
    }
}

/** 仅接受 HTTPS 域名源，拒绝含用户信息、端口、路径或查询参数的线路。 */
internal fun validOrigin(raw: String): String? {
    if (!raw.startsWith("https://") || raw.removePrefix("https://").removeSuffix("/").any { it in "/@?#:\\" || it.isWhitespace() }) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    val labels = url.host.split('.')
    if (labels.size < 2 || labels.last().none { it.isLetter() } ||
        labels.any { !it.matches(Regex("[a-z0-9-]{1,63}")) || it.startsWith('-') || it.endsWith('-') }
    ) return null
    return "https://${url.host}"
}

/** 动态线路限于已知服务域名及其子域，新增独立域名需要在配置中登记。 */
internal fun apiOrigin(raw: String): String? = validOrigin(raw)?.takeIf { origin ->
    val host = origin.removePrefix("https://")
    JmConfig.BUILTIN_HOSTS.any { known ->
        val root = known.removePrefix("www.")
        host == root || host.endsWith(".$root")
    }
}

internal fun imageOrigin(raw: String): String? = validOrigin(raw)?.takeIf { origin ->
    val host = origin.removePrefix("https://")
    host in JmConfig.IMAGE_SHARDS || host.matches(Regex("""cdn-msp[23]?[.]jmapiproxy[123][.]cc"""))
}
