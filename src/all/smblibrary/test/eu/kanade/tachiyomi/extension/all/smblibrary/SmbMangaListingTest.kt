package eu.kanade.tachiyomi.extension.all.smblibrary

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.SocketTimeoutException

class SmbMangaListingTest {
    @Test
    fun oneBrowseUsesOneSessionForAllDirectoryListings() {
        val session = FakeSession()
        assertEquals(listOf("Author/Work"), session.listing.entries(config, refresh = true).map { it.relativePath })
        assertEquals(1, session.browses)
        assertEquals(listOf("", "Author", "Author/Work"), session.directories)
    }

    @Test
    fun searchWithinTtlUsesTheCachedDiscoveryWithoutListingAgain() {
        val session = FakeSession()
        val browsed = session.listing.entries(config, refresh = true)
        session.nowMillis = 299_999
        assertEquals(browsed, session.listing.entries(config, refresh = false))
        assertEquals(1, session.browses)
        assertEquals(3, session.directories.size)
    }

    @Test
    fun browseRefreshIgnoresTheCachedDiscovery() {
        val session = FakeSession()
        session.listing.entries(config, refresh = true)
        session.listing.entries(config, refresh = true)
        assertEquals(2, session.browses)
        assertEquals(6, session.directories.size)
    }

    @Test
    fun searchRescansWhenTheCacheReachesFiveMinutes() {
        val session = FakeSession()
        session.listing.entries(config, refresh = false)
        session.nowMillis = 300_000
        session.listing.entries(config, refresh = false)
        assertEquals(2, session.browses)
        assertEquals(6, session.directories.size)
    }

    @Test
    fun searchRescansAfterLocationOrOtherConnectionSettingsChange() {
        val session = FakeSession()
        session.listing.entries(config, refresh = false)
        val differentRoot = config.copy(rootPath = "Test root")
        session.listing.entries(differentRoot, refresh = false)
        assertEquals(2, session.browses)

        session.listing.invalidate()
        session.listing.entries(differentRoot.copy(timeoutMillis = 5000), refresh = false)
        assertEquals(3, session.browses)
        assertEquals(9, session.directories.size)
    }

    @Test
    fun changingAnyMangaSettingInvalidatesCachedSearchDiscovery() {
        val defaults = MangaSettings()
        val changes = listOf(
            defaults.copy(discoveryDepth = MangaSettings.DISCOVERY_OFF),
            defaults.copy(readComicInfo = false),
            defaults.copy(useCover = false),
        )
        for (settings in changes) {
            val session = FakeSession()
            session.listing.entries(config, refresh = true, settings = defaults)
            assertEquals(1, session.browses)
            session.listing.entries(config, refresh = false, settings = settings)
            assertEquals(2, session.browses)
            session.listing.entries(config, refresh = false, settings = settings)
            assertEquals(2, session.browses)
        }
    }

    @Test
    fun currentMangaSettingsUsesDefaultsForEmptyPreferences() {
        assertEquals(MangaSettings(3, readComicInfo = true, useCover = true), TestPreferences().preferences.currentMangaSettings())
    }

    @Test
    fun discoveryDepthZeroTurnsDiscoveryOff() {
        val prefs = TestPreferences().preferences
        prefs.edit().putString(PREF_DISCOVERY_DEPTH, "0").apply()
        assertEquals(MangaSettings.DISCOVERY_OFF, prefs.currentMangaSettings().discoveryDepth)
    }

    @Test
    fun invalidDiscoveryDepthsFallBackToThree() {
        val prefs = TestPreferences().preferences
        for (value in listOf("1", "99", "abc")) {
            prefs.edit().putString(PREF_DISCOVERY_DEPTH, value).apply()
            assertEquals(value, 3, prefs.currentMangaSettings().discoveryDepth)
        }
    }

    @Test
    fun editingEachMangaPreferenceNotifiesTheCacheInvalidationListener() {
        val changes: List<(SharedPreferences.Editor) -> SharedPreferences.Editor> = listOf(
            { it.putString("smb_discovery_depth", "0") },
            { it.putBoolean("smb_read_comic_info", false) },
            { it.putBoolean("smb_use_cover", false) },
        )
        for (change in changes) {
            val prefs = TestPreferences().preferences
            val session = FakeSession()
            prefs.registerOnSharedPreferenceChangeListener(session.listing.preferenceChangeListener)
            session.listing.entries(config, refresh = false)
            change(prefs.edit()).apply()
            // Pass the same discovery options so only the listener can invalidate this snapshot.
            session.listing.entries(config, refresh = false)
            assertEquals(2, session.browses)
        }
    }

    @Test
    fun searchRetriesAfterFailedScanWithoutUsingStaleOrPartialResults() {
        for (seedCache in listOf(false, true)) {
            val session = FakeSession()
            if (seedCache) {
                val previous = session.listing.entries(config, refresh = true)
                assertEquals(listOf("Author/Work"), previous.map { it.relativePath })
            }
            session.workPath = "Author/Partial"
            val timeout = SmbLibraryException.Timeout(SocketTimeoutException())
            session.interruption = timeout
            val failure = assertThrows(SmbLibraryException.Timeout::class.java) {
                session.listing.entries(config, refresh = seedCache)
            }
            assertSame(timeout, failure)
            assertEquals(listOf("", "Author", "Author/Partial", "Interrupted"), session.directories.takeLast(4))

            val previousScans = session.browses
            session.interruption = null
            session.workPath = "Author/Fresh"
            val results = session.listing.entries(config, refresh = false)
            assertEquals(listOf("Author/Fresh"), results.map { it.relativePath })
            assertEquals(previousScans + 1, session.browses)
            assertEquals(listOf("", "Author", "Author/Fresh"), session.directories.takeLast(3))
        }
    }

    private class FakeSession {
        var browses = 0
        var nowMillis = 0L
        var workPath = "Author/Work"
        var interruption: SmbLibraryException.Timeout? = null
        val directories = mutableListOf<String>()
        val listing = SmbLibrary.MangaListing(
            browse = { _, scan ->
                browses++
                DirectoryBrowser { path ->
                    directories += path
                    when (path) {
                        "" -> buildList {
                            add(RemoteEntry("Author", "Author", true, 0, 0))
                            if (interruption != null) add(RemoteEntry("Interrupted", "Interrupted", true, 0, 0))
                        }
                        "Author" -> listOf(RemoteEntry(workPath, workPath.substringAfterLast('/'), true, 0, 0))
                        workPath -> listOf(RemoteEntry("$workPath/cover.jpg", "cover.jpg", false, 0, 0))
                        "Interrupted" -> throw checkNotNull(interruption)
                        else -> error("Unexpected directory: $path")
                    }
                }.scan()
            },
            nowMillis = { nowMillis },
        )
    }

    private class TestPreferences {
        private val values = mutableMapOf<String, Any>()
        private val listeners = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        val preferences = proxy(SharedPreferences::class.java) { _, name, args ->
            when (name) {
                "getString", "getBoolean" -> values[args[0]] ?: args[1]
                "registerOnSharedPreferenceChangeListener" -> {
                    listeners += args[0] as SharedPreferences.OnSharedPreferenceChangeListener
                    null
                }
                "edit" -> editor()
                else -> error("Unexpected preference call: $name")
            }
        }

        private fun editor(): SharedPreferences.Editor {
            val pending = mutableMapOf<String, Any>()
            return proxy(SharedPreferences.Editor::class.java) { instance, name, args ->
                when (name) {
                    "putString", "putBoolean" -> instance.also { pending[args[0] as String] = args[1] }
                    "apply" -> {
                        pending.forEach { (key, value) ->
                            if (values.put(key, value) != value) listeners.forEach { it.onSharedPreferenceChanged(preferences, key) }
                        }
                        null
                    }
                    else -> error("Unexpected preference editor call: $name")
                }
            }
        }

        private fun <T> proxy(type: Class<T>, invoke: (Any, String, Array<out Any>) -> Any?): T = type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { instance, method, args ->
                invoke(instance, method.name, args ?: emptyArray())
            },
        )!!
    }

    companion object {
        private val config = SmbConfig("example.invalid", 445, "share", "", "", "", "", 10000)
    }
}
