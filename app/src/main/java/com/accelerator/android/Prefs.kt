package com.accelerator.android

/**
 * 轻量偏好设置 —— 对应 FastGithub UI 里的"设置"。
 */
internal class Prefs(private val sp: android.content.SharedPreferences) {

    var autoStart: Boolean
        get() = sp.getBoolean(KEY_AUTO_START, false)
        set(v) = sp.edit().putBoolean(KEY_AUTO_START, v).apply()

    var showRawLog: Boolean
        get() = sp.getBoolean(KEY_RAW_LOG, false)
        set(v) = sp.edit().putBoolean(KEY_RAW_LOG, v).apply()

    var lastKnownState: String
        get() = sp.getString(KEY_LAST_STATE, "") ?: ""
        set(v) = sp.edit().putString(KEY_LAST_STATE, v).apply()

    companion object {
        const val NAME = "accelerator_prefs"
        const val KEY_EXEMPT = "exempt"
        private const val KEY_AUTO_START = "auto_start"
        private const val KEY_RAW_LOG = "raw_log"
        private const val KEY_LAST_STATE = "last_state"
    }
}
