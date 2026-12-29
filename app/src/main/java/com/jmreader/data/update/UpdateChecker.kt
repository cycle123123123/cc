package com.jmreader.data.update

import com.jmreader.core.awaitResponse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build

import androidx.core.content.FileProvider

import com.jmreader.BuildConfig
import com.jmreader.data.JmRepository

import java.io.File
import java.io.IOException

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
/** GitHub Release 里的一条更新信息。 */
data class UpdateInfo(
    val version: String,
    val notes: String,
    val downloadUrl: String,
    val sizeBytes: Long,
)

/** 手动检查更新的结果：区分「有新版本」「已是最新」「检查失败」。 */
sealed interface UpdateCheckResult {
    data class Available(val info: UpdateInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Failed(val message: String? = null) : UpdateCheckResult
}

@Serializable
private data class GhRelease(
    @kotlinx.serialization.SerialName("tag_name") val tagName: String = "",
    val body: String = "",
    val assets: List<GhAsset> = emptyList(),
)

@Serializable
private data class GhAsset(
    val name: String = "",
    @kotlinx.serialization.SerialName("browser_download_url") val url: String = "",
    val size: Long = 0,
)

/**
 * 应用内更新：查 GitHub 最新的 release，和 [BuildConfig.VERSION_NAME] 比版本。
 * 结果缓存 15 分钟，避免每次启动都打一枪（未认证 API 每小时只有 60 次）。
 */
class UpdateChecker private constructor(
    private val appContext: Context,
    http: OkHttpClient,
) {

    private val http = http
    private val prefs = appContext.getSharedPreferences("jmreader_update", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    val currentVersion: String get() = BuildConfig.VERSION_NAME

    /** @return 有新版本时返回信息，否则 null */
    suspend fun checkIfDue(force: Boolean = false): UpdateInfo? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val checkedAt = prefs.getLong(KEY_CHECKED_AT, 0)
        if (!force && now - checkedAt < CHECK_TTL_MS) return@withContext cached()

        val fetched = com.jmreader.core.runCatchingCancellable { fetchLatest() }.getOrNull()
        if (fetched == null) {
            return@withContext cached()
        }
        store(fetched, now)
        fetched.takeIf { isNewer(it.version, currentVersion) }
    }

    /**
     * 手动检查更新：忽略 15 分钟 TTL、强制走网络、失败时不回退到过期缓存。
     * 让 UI 能区分「已是最新」和「检查失败」。
     */
    suspend fun checkManual(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val fetched = try {
            fetchLatest()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext UpdateCheckResult.Failed(e.message)
        }
        store(fetched, System.currentTimeMillis())
        if (isNewer(fetched.version, currentVersion)) {
            UpdateCheckResult.Available(fetched)
        } else {
            UpdateCheckResult.UpToDate
        }
    }

    private fun store(fetched: UpdateInfo, now: Long) {
        prefs.edit()
            .putLong(KEY_CHECKED_AT, now)
            .putString(KEY_VERSION, fetched.version)
            .putString(KEY_NOTES, fetched.notes)
            .putString(KEY_URL, fetched.downloadUrl)
            .putLong(KEY_SIZE, fetched.sizeBytes)
            .apply()
    }

    private suspend fun fetchLatest(): UpdateInfo {
        val request = Request.Builder()
            .url(API_URL)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", "JMReader")
            .header("Accept", "application/vnd.github+json")
            .build()
        http.newCall(request).awaitResponse().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val source = response.body?.source() ?: throw IOException("缺少版本資訊")
            if (source.request(1_048_577)) throw IOException("版本資訊過大")
            val body = source.readUtf8()
            val release = json.decodeFromString(GhRelease.serializer(), body)
            val asset = release.assets.firstOrNull { it.name == APK_NAME }
                ?: throw IOException("Release 裡沒有 apk 安裝包")
            val version = release.tagName.trim().removePrefix("v")
            val info = UpdateInfo(
                version = version,
                notes = release.body.take(500),
                downloadUrl = asset.url,
                sizeBytes = asset.size,
            )
            if (!validReleaseAsset(info)) throw IOException("版本或安裝包資訊無效")
            return info
        }
    }

    private fun cached(): UpdateInfo? {
        val version = prefs.getString(KEY_VERSION, null) ?: return null
        val url = prefs.getString(KEY_URL, null) ?: return null
        if (!isNewer(version, currentVersion)) return null
        return UpdateInfo(
            version = version,
            notes = prefs.getString(KEY_NOTES, "").orEmpty(),
            downloadUrl = url,
            sizeBytes = prefs.getLong(KEY_SIZE, 0),
        ).takeIf(::validReleaseAsset)
    }

    /**
     * 下载 APK 到 cache/update。
     * 直连 GitHub 失败时依次尝试几个公共加速镜像（国内网络常见连不上 github.com）。
     */
    private suspend fun download(info: UpdateInfo, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        val dir = File(appContext.cacheDir, "update").apply { mkdirs() }
        val url = info.downloadUrl
        if (!isNewer(info.version, currentVersion) || !validReleaseAsset(info)) throw IOException("無效更新資訊")
        dir.listFiles()?.filter { it.name.startsWith("jmreader-") && it.extension == "apk" &&
            System.currentTimeMillis() - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
        for (prefix in DOWNLOAD_PREFIXES) {
            currentCoroutineContext().ensureActive()
            val target = File.createTempFile("jmreader-", ".apk", dir)
            var verified = false
            try {
                downloadFrom(prefix + url, target, info.sizeBytes, onProgress)
                currentCoroutineContext().ensureActive()
                verifyUpdate(target, info.version)
                verified = true
                return@withContext target
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            } finally {
                if (!verified) target.delete()
            }
        }
        throw (lastError as? IOException) ?: IOException(lastError?.message ?: "下載失敗")
    }

    private suspend fun downloadFrom(url: String, target: File, expected: Long, onProgress: (Int) -> Unit) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "JMReader")
            .build()
        http.newCall(request).awaitResponse().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("響應為空")
            if (!response.request.url.isHttps || (body.contentLength() >= 0 && body.contentLength() != expected))
                throw IOException("安裝包來源或長度異常")
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    copyUpdate(input, output, expected, onProgress)
                }
            }
        }
    }

    /** 下载并验证后优先尝试静默安装，失败则使用系统安装器。 */
    suspend fun installUpdate(info: UpdateInfo, onProgress: (Int) -> Unit = {}) {
        val file = download(info, onProgress)
        var handedOff = false
        try {
            currentCoroutineContext().ensureActive()
            if (!tryRootInstall(file)) {
                withContext(Dispatchers.Main) {
                    install(file)
                    handedOff = true
                }
            }
        } finally {
            if (!handedOff) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { file.delete() }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyUpdate(file: File, version: String) {
        val pm = appContext.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val installed = pm.getPackageInfo(appContext.packageName, flags)
        val candidate = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw IOException("無法讀取安裝包")
        fun code(pkg: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode.toLong()
        if (!validUpgrade(version, candidate.versionName, code(installed), code(candidate))) throw IOException("安裝包版本不符")
        val expected = packageSigners(installed)
        if (!matchesInstalledIdentity(appContext.packageName, expected, candidate.packageName, packageSigners(candidate))) {
            throw IOException("安裝包的套件名稱或簽章與目前版本不符")
        }
    }

    @Suppress("DEPRECATION")
    private fun packageSigners(info: PackageInfo): Set<Signature> =
        if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners.orEmpty().toSet()
        } else {
            info.signatures.orEmpty().toSet()
        }

    /** 拉起系统安装器（需要用户允许「安装未知应用」）。 */
    private fun install(file: File) {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        appContext.startActivity(intent)
    }

    /**
     * 有 root 时静默安装（su + pm install）。
     * 首次会弹 Magisk/SuperSU 授权框；失败返回 false，由调用方回退到系统安装器。
     */
    private suspend fun tryRootInstall(file: File): Boolean = withContext(Dispatchers.IO) {
        val path = "'" + file.absolutePath.replace("'", "'\"'\"'") + "'"
        // Stream the already-verified APK from private storage through stdin.
        val command = "exec pm install -r -S ${file.length()} - < $path >/dev/null 2>&1"
        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (_: IOException) {
            return@withContext false
        }
        try {
            withTimeoutOrNull(120_000) { runInterruptible { process.waitFor() == 0 } } ?: false
        } finally {
            process.destroy()
        }
    }

    companion object {
        private const val API_URL = "https://api.github.com/repos/cycle123123123/cc/releases/latest"
        private const val MAX_APK = 64L * 1024 * 1024
        private const val APK_NAME = "jmreader.apk"
        private const val KEY_CHECKED_AT = "checked_at"
        private const val KEY_VERSION = "version"
        private const val KEY_NOTES = "notes"
        private const val KEY_URL = "url"
        private const val KEY_SIZE = "size"
        private const val CHECK_TTL_MS = 15L * 60L * 1000L

        /** 直连 + 公共加速镜像；依次尝试，第一个成功即返回。 */
        private val DOWNLOAD_PREFIXES = listOf(
            "",
            "https://ghfast.top/",
            "https://gh-proxy.com/",
            "https://ghproxy.net/",
        )

        @Volatile
        private var instance: UpdateChecker? = null

        internal suspend fun copyUpdate(
            input: java.io.InputStream,
            output: java.io.OutputStream,
            expected: Long,
            progress: (Int) -> Unit,
        ) {
            if (expected !in 1..MAX_APK) throw IOException("安裝包大小異常")
            val buffer = ByteArray(64 * 1024)
            var read = 0L
            var lastPercent = -1
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (read + count > expected) throw IOException("安裝包過大")
                output.write(buffer, 0, count)
                read += count
                val percent = (read * 100 / expected).toInt()
                if (percent != lastPercent) {
                    lastPercent = percent
                    progress(percent)
                }
            }
            if (read != expected) throw IOException("安裝包不完整")
        }

        internal fun validReleaseAsset(info: UpdateInfo): Boolean =
            info.version.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+")) && info.sizeBytes in 1..MAX_APK &&
                info.downloadUrl == "https://github.com/cycle123123123/cc/releases/download/v${info.version}/$APK_NAME"

        internal fun validUpgrade(target: String, archive: String?, installedCode: Long, archiveCode: Long) =
            target == archive && archiveCode > installedCode

        internal fun <T> matchesInstalledIdentity(
            installedPackage: String,
            installedSigners: Set<T>,
            archivePackage: String,
            archiveSigners: Set<T>,
        ): Boolean = archivePackage == installedPackage &&
            installedSigners.isNotEmpty() && archiveSigners == installedSigners

        fun of(context: Context): UpdateChecker =
            instance ?: synchronized(this) {
                instance ?: UpdateChecker(
                    context.applicationContext,
                    JmRepository.of(context).okHttpClient,
                ).also { instance = it }
            }

        /** "0.2.2" > "0.2.1" */
        internal fun isNewer(latest: String, current: String): Boolean {
            if (listOf(latest, current).any { value -> value.split('.').any { part ->
                    part.isEmpty() || !part.all(Char::isDigit) || part.toIntOrNull() == null
                } }) return false
            val a = latest.split('.').mapNotNull { it.trim().toIntOrNull() }
            val b = current.split('.').mapNotNull { it.trim().toIntOrNull() }
            if (a.isEmpty()) return false
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }
    }
}
