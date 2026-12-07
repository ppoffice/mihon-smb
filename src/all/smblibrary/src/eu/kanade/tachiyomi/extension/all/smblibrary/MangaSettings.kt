package eu.kanade.tachiyomi.extension.all.smblibrary

import android.content.SharedPreferences

internal const val PREF_DISCOVERY_DEPTH = "smb_discovery_depth"
internal const val PREF_READ_COMIC_INFO = "smb_read_comic_info"
internal const val PREF_USE_COVER = "smb_use_cover"

internal val DEFAULT_MANGA_SETTINGS = MangaSettings()

internal data class MangaSettings(
    val discoveryDepth: Int = DEFAULT_DEPTH,
    val readComicInfo: Boolean = true,
    val useCover: Boolean = true,
) {
    companion object {
        const val DEFAULT_DEPTH = 3
        const val MAX_DEPTH = 8
        const val DISCOVERY_OFF = 0
    }
}

internal fun parseDiscoveryDepth(value: String?): Int = value?.toIntOrNull()
    ?.takeIf { it == MangaSettings.DISCOVERY_OFF || it in 2..MangaSettings.MAX_DEPTH }
    ?: MangaSettings.DEFAULT_DEPTH

internal fun SharedPreferences.currentMangaSettings() = MangaSettings(
    discoveryDepth = parseDiscoveryDepth(getString(PREF_DISCOVERY_DEPTH, null)),
    readComicInfo = getBoolean(PREF_READ_COMIC_INFO, DEFAULT_MANGA_SETTINGS.readComicInfo),
    useCover = useCoverImages(),
)

internal fun SharedPreferences.useCoverImages(): Boolean = getBoolean(PREF_USE_COVER, DEFAULT_MANGA_SETTINGS.useCover)
