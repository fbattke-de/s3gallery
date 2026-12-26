package org.fossify.gallery.s3

import android.content.Context
import androidx.core.content.edit

class S3Settings(context: Context) {
    // a file of its own: the library must not get into exported settings
    private val prefs = context.getSharedPreferences("s3", Context.MODE_PRIVATE)

    /** rclone path of the library, e.g. "secret:" */
    var library: String
        get() = prefs.getString("library", "")!!
        set(value) = prefs.edit { putString("library", value) }

    /** shown for the top folder of the library, empty for the default */
    var displayName: String
        get() = prefs.getString("display_name", "")!!
        set(value) = prefs.edit {
            val name = value.replace(Regex("\\s+"), " ").trim().take(MAX_NAME_LENGTH)
            putString("display_name", name.dropLastWhile { it.isHighSurrogate() }.trim())
        }

    var indexName: String
        get() = prefs.getString("index_name", "")!!
        set(value) = prefs.edit { putString("index_name", value) }

    var lastUpdate: Long
        get() = prefs.getLong("last_update", 0)
        set(value) = prefs.edit { putLong("last_update", value) }

    /** applies to loading all thumbnails in advance, not to pictures the user looks at */
    var onlyUnmetered: Boolean
        get() = prefs.getBoolean("only_unmetered", true)
        set(value) = prefs.edit { putBoolean("only_unmetered", value) }

    var cacheLimit: Long
        get() = prefs.getLong("cache_limit", DEFAULT_CACHE_LIMIT)
        set(value) = prefs.edit { putLong("cache_limit", value) }

    companion object {
        private const val MAX_NAME_LENGTH = 50
        const val DEFAULT_CACHE_LIMIT = 1_000_000_000L
    }
}
