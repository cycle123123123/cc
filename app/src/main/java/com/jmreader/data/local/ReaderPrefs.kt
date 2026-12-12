package com.jmreader.data.local

import android.content.Context
/**
 * `jmreader_reader` 的读写封装（文件名、key、默认值、类型全部保持原样）。
 *
 * 阅读器里的进度、书签、阅读模式、亮度、翻页动画、RTL、放大点击、方向锁定都走这里，
 * UI 层不再直接持有 SharedPreferences。
 */
class ReaderPrefs private constructor(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("jmreader_reader", Context.MODE_PRIVATE)

    var brightness: Float
        get() = prefs.getFloat("brightness", -1f)
        set(value) = prefs.edit().putFloat("brightness", value).apply()

    var animate: Boolean
        get() = prefs.getBoolean("animate", true)
        set(value) = prefs.edit().putBoolean("animate", value).apply()

    var rtl: Boolean
        get() = prefs.getBoolean("rtl", false)
        set(value) = prefs.edit().putBoolean("rtl", value).apply()

    var tapWhenZoomed: Boolean
        get() = prefs.getBoolean("tap_when_zoomed", false)
        set(value) = prefs.edit().putBoolean("tap_when_zoomed", value).apply()

    var lockOrientation: Boolean
        get() = prefs.getBoolean("lock_orientation", true)
        set(value) = prefs.edit().putBoolean("lock_orientation", value).apply()

    /** 阅读模式：`vertical`（默认）/ `horizontal`。 */
    var vertical: Boolean
        get() = prefs.getString("mode", "vertical") != "horizontal"
        set(value) = prefs.edit()
            .putString("mode", if (value) "vertical" else "horizontal")
            .apply()

    fun progress(cid: Long): Int = prefs.getInt("progress_$cid", 0).coerceAtLeast(0)

    fun saveProgress(cid: Long, page: Int) {
        prefs.edit().putInt("progress_$cid", page).apply()
    }

    /**
     * 书签只保留一条：`page == null` 表示移除。
     * 旧版本用 `bookmarks_$cid` 存逗号分隔的多值，读取时兼容并只取最后一个。
     */
    fun bookmark(cid: Long): Int? {
        val key = "bookmark_$cid"
        return resolveBookmark(
            explicitPresent = prefs.contains(key),
            explicitValue = prefs.getInt(key, -1),
            legacy = prefs.getString("bookmarks_$cid", null),
        )
    }

    fun saveBookmark(cid: Long, page: Int?) {
        val editor = prefs.edit()
        if (page == null) editor.remove("bookmark_$cid") else editor.putInt("bookmark_$cid", page)
        // 清掉舊版多值格式，避免被兼容逻辑復活
        editor.remove("bookmarks_$cid")
        editor.apply()
    }

    /** 备份用：所有阅读进度（key = cid 字符串）。 */
    fun exportProgress(): Map<String, Int> = prefs.all.entries
        .mapNotNull { (key, value) ->
            if (!key.startsWith("progress_")) return@mapNotNull null
            val cid = key.removePrefix("progress_").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            (value as? Int)?.let { cid to it }
        }
        .toMap()

    /** 备份用：所有书签。 */
    fun exportBookmarks(): Map<String, Int> {
        val cids = prefs.all.keys.mapNotNull { key ->
            when {
                key.startsWith("bookmark_") -> key.removePrefix("bookmark_")
                key.startsWith("bookmarks_") -> key.removePrefix("bookmarks_")
                else -> null
            }?.takeIf { it.isNotBlank() && it.toLongOrNull() != null }
        }.toSet()

        return cids.mapNotNull { cid ->
            bookmark(cid.toLong())?.let { cid to it }
        }.toMap()
    }

    /** 从备份恢复进度与书签（不覆盖其它阅读设置）。 */
    fun restoreProgress(progress: Map<String, Int>, bookmarks: Map<String, Int>) {
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith("progress_") || it.startsWith("bookmark_") || it.startsWith("bookmarks_") }
            .forEach { editor.remove(it) }
        progress.forEach { (cid, page) ->
            cid.toLongOrNull()?.let { editor.putInt("progress_$it", page.coerceAtLeast(0)) }
        }
        bookmarks.forEach { (cid, page) ->
            cid.toLongOrNull()?.let { editor.putInt("bookmark_$it", page.coerceAtLeast(0)) }
        }
        editor.apply()
    }

    companion object {
        @Volatile
        private var instance: ReaderPrefs? = null

        fun of(context: Context): ReaderPrefs =
            instance ?: synchronized(this) {
                instance ?: ReaderPrefs(context.applicationContext).also { instance = it }
            }
    }
}

internal fun resolveBookmark(
    explicitPresent: Boolean,
    explicitValue: Int,
    legacy: String?,
): Int? {
    if (explicitPresent) return explicitValue.takeIf { it >= 0 }
    return legacy?.split(",")
        ?.mapNotNull { it.trim().toIntOrNull() }
        ?.lastOrNull()
        ?.takeIf { it >= 0 }
}

/** `jmreader` 里 UI 层用到的零散配置。 */
class AppPrefs private constructor(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("jmreader", Context.MODE_PRIVATE)

    /** 用户点过「知道了」的协议版本号，空串表示没点过。 */
    var dismissedProtocol: String
        get() = prefs.getString("dismissed_protocol", null).orEmpty()
        set(value) = prefs.edit().putString("dismissed_protocol", value).apply()

    /** 0 = 跟隨系統，1 = 淺色，2 = 深色（見 `ThemeMode`）。 */
    var themeMode: Int
        get() = themeModeState.intValue
        set(value) {
            themeModeState.intValue = value
            prefs.edit().putInt("theme_mode", value).apply()
        }

    /** 後台多任務隱私防窺（FLAG_SECURE：隱藏多任務縮略圖 / 禁止截屏）。 */
    var privacySecure: Boolean
        get() = privacySecureState.value
        set(value) {
            privacySecureState.value = value
            prefs.edit().putBoolean("privacy_secure", value).apply()
        }

    val privacySecureState = androidx.compose.runtime.mutableStateOf(
        prefs.getBoolean("privacy_secure", false),
    )

    /** 供主题实时切换读取的快照状态（改它就会重组，不需要 recreate）。 */
    val themeModeState = androidx.compose.runtime.mutableIntStateOf(
        prefs.getInt("theme_mode", 0),
    )

    companion object {
        @Volatile
        private var instance: AppPrefs? = null

        fun of(context: Context): AppPrefs =
            instance ?: synchronized(this) {
                instance ?: AppPrefs(context.applicationContext).also { instance = it }
            }
    }
}
