package com.jmreader.data.page

import android.content.SharedPreferences

import com.jmreader.core.JmConfig
import com.jmreader.core.awaitResponse
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

import okhttp3.OkHttpClient
import okhttp3.Request
/**
 * 图源（CDN host）：手动选择、测速最优、图片 URL 重写。
 * 由 [com.jmreader.data.JmRepository] 持有并委托，prefs key 与取值规则不变。
 */
internal class ImageHostManager(
    private val prefs: SharedPreferences,
    private val http: OkHttpClient,
) {

    init {
        if (!prefs.getBoolean(KEY_IMG_SHARD_V2, false)) {
            val editor = prefs.edit().putBoolean(KEY_IMG_SHARD_V2, true)
            if (prefs.getInt(KEY_IMG_SHARD, JmConfig.IMAGE_SHARD_AUTO) == 5) {
                editor.putInt(KEY_IMG_SHARD, JmConfig.IMAGE_SHARD_BEST)
            }
            editor.apply()
        }
    }

    /** 图源：0 = 自动优选，1..N = 指定 host，-1 = 测速最优。 */
    private var revision = 0L
    var imageShard: Int
        get() {
            val saved = prefs.getInt(KEY_IMG_SHARD, JmConfig.IMAGE_SHARD_AUTO)
            return if (saved == JmConfig.IMAGE_SHARD_BEST) saved else saved.coerceIn(0, JmConfig.IMAGE_SHARDS.size)
        }
        @Synchronized set(value) {
            revision++
            val normalized = if (value == JmConfig.IMAGE_SHARD_BEST) value else value.coerceIn(0, JmConfig.IMAGE_SHARDS.size)
            prefs.edit().putInt(KEY_IMG_SHARD, normalized).apply()
        }

    val autoImageHost: String
        get() = prefs.getString(KEY_AUTO_HOST, JmConfig.IMAGE_SHARDS.first())
            ?.takeIf { it in JmConfig.IMAGE_SHARDS } ?: JmConfig.IMAGE_SHARDS.first()

    /**
     * 首次进阅读器时后台自动测一次图源，之后 24 小时内不再测。
     * 不改变界面状态，后续翻页会直接走更快的 CDN。
     */
    suspend fun maybeAutoBenchmark(sampleUrl: String) = withContext(Dispatchers.IO) {
        if (imageShard != JmConfig.IMAGE_SHARD_AUTO) return@withContext
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_AUTO_BENCH_AT, 0) < AUTO_BENCH_TTL_MS) return@withContext
        measure(sampleUrl, automatic = true)
        Unit
    }

    /**
     * 对候选 CDN host 并发 HEAD 测速，选最快的并切到「测速最优」。
     * @return (图源序号 1..N, 耗时毫秒)，全部失败返回 null
     */
    suspend fun benchmarkImageHosts(sampleUrl: String): Pair<Int, Long>? = measure(sampleUrl, false)

    private suspend fun measure(sampleUrl: String, automatic: Boolean): Pair<Int, Long>? = withContext(Dispatchers.IO) {
        if (!sampleUrl.startsWith("https://") && !sampleUrl.startsWith("http://")) return@withContext null
        val ticket = synchronized(this@ImageHostManager) {
            if (automatic && imageShard != JmConfig.IMAGE_SHARD_AUTO) return@withContext null
            ++revision
        }

        val results = coroutineScope {
            JmConfig.IMAGE_SHARDS.mapIndexed { index, host ->
                index + 1 to async {
                    val url = replaceHost(sampleUrl, host)
                    val started = System.currentTimeMillis()
                    val ok = com.jmreader.core.runCatchingCancellable {
                        val request = Request.Builder()
                            .url(url)
                            .header("Referer", JmConfig.WEB_REFERER)
                            .header("User-Agent", JmConfig.USER_AGENT)
                            .head()
                            .build()
                        http.newCall(request).apply { timeout().timeout(4, java.util.concurrent.TimeUnit.SECONDS) }.awaitResponse().use { it.isSuccessful }
                    }.getOrDefault(false)
                    if (ok) System.currentTimeMillis() - started else Long.MAX_VALUE
                }
            }.map { (index, deferred) -> index to deferred.await() }
        }

        val best = results.filter { it.second != Long.MAX_VALUE }.minByOrNull { it.second }
            ?: return@withContext null
        synchronized(this@ImageHostManager) {
            if (revision != ticket) return@withContext null
            val editor = prefs.edit().putString(KEY_AUTO_HOST, JmConfig.IMAGE_SHARDS[best.first - 1])
            if (automatic) editor.putLong(KEY_AUTO_BENCH_AT, System.currentTimeMillis())
            else editor.putInt(KEY_IMG_SHARD, JmConfig.IMAGE_SHARD_BEST)
            editor.apply()
        }
        best
    }

    /** 图源切换：只替换 host，路径和参数保持接口返回的原样。 */
    fun rewrite(url: String): String = when (val index = imageShard) {
        JmConfig.IMAGE_SHARD_AUTO -> if (prefs.contains(KEY_AUTO_HOST)) replaceHost(url, autoImageHost) else url
        JmConfig.IMAGE_SHARD_BEST -> replaceHost(url, autoImageHost)
        else -> JmConfig.IMAGE_SHARDS.getOrNull(index - 1)?.let { replaceHost(url, it) } ?: url
    }

    private fun replaceHost(url: String, host: String): String =
        url.toHttpUrlOrNull()?.newBuilder()?.host(host)?.build()?.toString() ?: url

    companion object {
        private const val KEY_IMG_SHARD = "img_shard"
        private const val KEY_IMG_SHARD_V2 = "img_shard_v2"
        private const val KEY_AUTO_HOST = "auto_host"
        private const val KEY_AUTO_BENCH_AT = "auto_bench_at"
        private const val AUTO_BENCH_TTL_MS = 24L * 60L * 60L * 1000L
    }
}
