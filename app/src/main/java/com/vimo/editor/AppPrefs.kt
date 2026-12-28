package com.vimo.editor

import android.content.Context
import android.content.SharedPreferences

class AppPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("vimo_prefs", Context.MODE_PRIVATE)

    var themeId: String
        get() {
            val saved = prefs.getString("theme_id", null)
            if (!saved.isNullOrBlank()) return saved
            return if (prefs.getBoolean("dark_theme", true)) "catppuccin_mocha" else "catppuccin_latte"
        }
        set(value) {
            prefs.edit()
                .putString("theme_id", value)
                .putBoolean("dark_theme", com.vimo.editor.ui.VimoThemes.byId(value).isDark)
                .apply()
        }

    var isDarkTheme: Boolean
        get() = com.vimo.editor.ui.VimoThemes.byId(themeId).isDark
        set(value) {
            themeId = if (value) "catppuccin_mocha" else "catppuccin_latte"
        }

    var fontSizeSp: Float
        get() = prefs.getFloat("font_size_sp", 14f)
        set(value) = prefs.edit().putFloat("font_size_sp", value.coerceIn(10f, 28f)).apply()

    var relativeLineNumbers: Boolean
        get() = prefs.getBoolean("relative_numbers", true)
        set(value) = prefs.edit().putBoolean("relative_numbers", value).apply()

    var wordWrap: Boolean
        get() = prefs.getBoolean("word_wrap", true)
        set(value) = prefs.edit().putBoolean("word_wrap", value).apply()

    var tabWidth: Int
        get() = prefs.getInt("tab_width", 4).coerceIn(2, 8)
        set(value) = prefs.edit().putInt("tab_width", value.coerceIn(2, 8)).apply()

    var expandTab: Boolean
        get() = prefs.getBoolean("expand_tab", true)
        set(value) = prefs.edit().putBoolean("expand_tab", value).apply()

    var jkTimeoutMs: Long
        get() = prefs.getLong("jk_timeout_ms", 250L)
        set(value) = prefs.edit().putLong("jk_timeout_ms", value.coerceIn(0L, 600L)).apply()

    /** Max file size in MB for cloud sync; 0 means unlimited. */
    var syncMaxFileSizeMb: Int
        get() = prefs.getInt("sync_max_file_size_mb", 10)
        set(value) = prefs.edit().putInt("sync_max_file_size_mb", value.coerceAtLeast(0)).apply()

    var syncSkipBinaryFiles: Boolean
        get() = prefs.getBoolean("sync_skip_binary_files", false)
        set(value) = prefs.edit().putBoolean("sync_skip_binary_files", value).apply()

    var activeWorkspaceId: String?
        get() = prefs.getString("active_workspace_id", null)
        set(value) = prefs.edit().putString("active_workspace_id", value).apply()

    var lastOpenedFilePath: String?
        get() = prefs.getString("last_opened_file", null)
        set(value) = prefs.edit().putString("last_opened_file", value).apply()

    var dropboxAppKey: String
        get() = prefs.getString("dropbox_app_key", null)
            ?.takeIf { it.isNotBlank() }
            ?: BuildConfig.DROPBOX_APP_KEY
        set(value) = prefs.edit().putString("dropbox_app_key", value.trim()).apply()

    var dropboxAccessToken: String?
        get() = prefs.getString("dropbox_access_token", null)
        set(value) = prefs.edit().putString("dropbox_access_token", value).apply()

    var dropboxRefreshToken: String?
        get() = prefs.getString("dropbox_refresh_token", null)
        set(value) = prefs.edit().putString("dropbox_refresh_token", value).apply()

    var dropboxTokenExpiryMs: Long
        get() = prefs.getLong("dropbox_token_expiry_ms", 0L)
        set(value) = prefs.edit().putLong("dropbox_token_expiry_ms", value).apply()

    var dropboxPkceVerifier: String?
        get() = prefs.getString("dropbox_pkce_verifier", null)
        set(value) = prefs.edit().putString("dropbox_pkce_verifier", value).apply()

    fun clearDropboxAuth() {
        prefs.edit()
            .remove("dropbox_access_token")
            .remove("dropbox_refresh_token")
            .remove("dropbox_token_expiry_ms")
            .remove("dropbox_pkce_verifier")
            .apply()
    }
}
