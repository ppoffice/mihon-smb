package eu.kanade.tachiyomi.extension.all.smblibrary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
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

    companion object {
        private val config = SmbConfig("example.invalid", 445, "share", "", "", "", "", 10000)
    }
}
