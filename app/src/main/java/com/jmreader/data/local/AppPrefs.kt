package com.jmreader.data.local

import android.content.Context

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
