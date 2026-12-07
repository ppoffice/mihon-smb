package eu.kanade.tachiyomi.extension.all.smblibrary

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import org.xml.sax.SAXNotRecognizedException
import org.xml.sax.SAXNotSupportedException
import org.xml.sax.helpers.XMLFilterImpl
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.xml.parsers.SAXParserFactory

class MangaDirectoryTest {
    @Test
    fun listingResolvesRealCoverLazilyBeforeDetails() {
        val cover = entry("CoVeR.JpG", 3)
        val remote = Directory(
            listOf(cover, entry("ComicInfo.xml")),
            mapOf(cover.name to "jpg"),
            roots = listOf(folder(BOOK), folder("Another work"), folder("Third work")),
        )
        val mangas = listMangaFolders(MangaSort.DEFAULT, remote::list, ::TestManga)
        assertEquals(3, mangas.size)
        assertTrue(mangas.none { it.initialized })
        val manga = mangas.single { it.url == PathCodec.mangaUrl(BOOK) }
        assertEquals(listOf(""), remote.listed)
        assertTrue(remote.opened.isEmpty())
        resolveDirectoryCover(manga.thumbnail_url!!, remote::list, remote::open) {
            error("A listed cover must not use a placeholder")
        }.use { response ->
            assertEquals("image/jpeg", response.body.contentType().toString())
            assertEquals("jpg", response.body.string())
        }
        assertEquals(listOf("", BOOK), remote.listed)
        assertEquals(listOf(cover.relativePath), remote.opened)
        assertEquals(remote.opened, remote.closed)
    }

    @Test
    fun othersListingIsInitializedAndDetailsStayUnchanged() {
        val remote = Directory(emptyList(), roots = listOf(RemoteEntry("Loose.cbz", "Loose.cbz", false, 1, 1)))
        val others = listMangaFolders(MangaSort.DEFAULT, remote::list, ::TestManga).single()
        assertTrue(others.initialized)
        assertEquals("others", others.title)
        assertEquals(PathCodec.rootFilesMangaUrl(), others.url)
        assertEquals(BundledCover.URL, others.thumbnail_url)

        others.title = "Cached title"
        others.status = SManga.COMPLETED
        others.initialized = false
        others.thumbnail_url = "https://example.org/unused.jpg"
        others.refreshRootFilesDetails()
        assertEquals("others", others.title)
        assertEquals(PathCodec.rootFilesMangaUrl(), others.url)
        assertEquals(BundledCover.URL, others.thumbnail_url)
        assertEquals("Files stored directly in the SMB root. PDF reading is not supported yet.", others.description)
        assertEquals(SManga.UNKNOWN, others.status)
        assertTrue(others.initialized)
        assertEquals(listOf(""), remote.listed)
        assertTrue(remote.opened.isEmpty())
    }

    @Test
    fun detailsReadCoverAndComicInfoFromOneCaseInsensitiveListing() {
        val cover = entry("Cover.JPG")
        val xml = entry("COMICINFO.XML")
        val remote = Directory(
            listOf(cover, xml),
            mapOf(
                xml.name to """
                    <ComicInfo xmlns:alt="http://www.w3.org/2001/XMLSchema" xmlns:ty="urn:other">
                      <Title>Issue title</Title><Series>Series title</Series><Writer>Writing Team</Writer>
                      <Summary>Story &amp; art</Summary><Number>2</Number><Translator>Ignored</Translator>
                      <Year>2000</Year><Month>6</Month><Day>15</Day>
                      <CoverArtist>Bea, Eve</CoverArtist><Letterer>Dan, Ana</Letterer>
                      <Inker>Bea, Cal</Inker><Colorist>Cal, Ana</Colorist><Penciller>Ana, Bea</Penciller>
                      <Genre>Action, Drama</Genre><Tags>Mystery, Drama</Tags>
                      <alt:Categories>Library tag</alt:Categories><ty:Categories>Wrong namespace</ty:Categories>
                      <alt:PublishingStatusTachiyomi>Publishing finished</alt:PublishingStatusTachiyomi>
                    </ComicInfo>
                """.trimIndent(),
            ),
        )
        val manga = manga().apply { thumbnail_url = "https://example.org/previous.jpg" }
        remote.refresh(manga)
        assertTrue(manga.initialized)
        assertEquals(listOf(BOOK), remote.listed)
        assertEquals(listOf(xml.relativePath), remote.opened)
        assertEquals(remote.opened, remote.closed)
        assertEquals(cover.relativePath, PathCodec.page(manga.thumbnail_url!!).pagePath)
        assertEquals("Series title", manga.title)
        assertEquals("Writing Team", manga.author)
        assertEquals("Story & art", manga.description)
        assertEquals("Ana, Bea, Cal, Dan, Eve", manga.artist)
        assertEquals("Action, Drama, Mystery, Drama, Library tag", manga.genre)
        assertEquals(SManga.PUBLISHING_FINISHED, manga.status)
    }

    @Test
    fun coverOnlyRefreshIsStableAndReplacementChangesItsUrl() {
        val cover = entry("cover.jpg", 12, 20)
        val manga = manga()
        Directory(listOf(cover)).refresh(manga)
        val firstUrl = manga.thumbnail_url!!
        assertEquals(BOOK, manga.title)
        assertEquals(cover.lastModifiedMillis, PathCodec.page(firstUrl).lastModifiedMillis)
        Directory(listOf(cover)).refresh(manga)
        assertEquals(firstUrl, manga.thumbnail_url)
        Directory(listOf(cover.copy(lastModifiedMillis = 30))).refresh(manga)
        val secondUrl = manga.thumbnail_url!!
        assertNotEquals(firstUrl, secondUrl)
        assertEquals(cover.relativePath, PathCodec.page(secondUrl).pagePath)
        Directory(listOf(cover.copy(size = 13, lastModifiedMillis = 30))).refresh(manga)
        assertNotEquals(secondUrl, manga.thumbnail_url)
        assertEquals(13L, PathCodec.page(manga.thumbnail_url!!).size)
    }

    @Test
    fun xmlOnlyStillUpdatesAndRetainsARealThumbnail() {
        val xml = entry("ComicInfo.xml")
        val remote = Directory(listOf(xml), mapOf(xml.name to "<ComicInfo><Writer>Ada</Writer></ComicInfo>"))
        val manga = manga().apply { thumbnail_url = "https://example.org/existing.jpg" }
        remote.refresh(manga)
        remote.refresh(manga)
        assertEquals("Ada", manga.author)
        assertEquals("https://example.org/existing.jpg", manga.thumbnail_url)
    }

    @Test
    fun missingFilesUseBundledCoverAndDirectoryTitleWithoutFollowingLookupAgain() {
        val remote = Directory(listOf(entry("cover.jpg", directory = true), entry("ComicInfo.xml", directory = true)))
        val manga = manga().apply { title = " " }
        val lookup = manga.thumbnail_url!!
        remote.refresh(manga)
        assertEquals(BOOK, manga.title)
        assertTrue(manga.initialized)
        assertNull(manga.author)
        assertEquals(BundledCover.URL, manga.thumbnail_url)
        resolveDirectoryCover(lookup, remote::list, remote::open) {
            PageResponseFactory.fromBytes(lookup, "image/png", byteArrayOf(1))
        }.use { assertEquals("image/png", it.body.contentType().toString()) }
        assertTrue(remote.opened.isEmpty())
    }

    @Test
    fun confirmedDeletedRootCoverDoesNotReuseItsStalePageUrl() {
        val manga = manga()
        Directory(listOf(entry("cover.jpg"))).refresh(manga)
        Directory(emptyList()).refresh(manga)
        assertEquals(BundledCover.URL, manga.thumbnail_url)
    }

    @Test
    fun fileRemovedAfterListingDoesNotBlockIndependentDetails() {
        val xml = entry("ComicInfo.xml")
        val cover = entry("cover.jpg")
        val files = listOf(xml, cover)
        val manga = manga().apply { author = "Prior author" }
        manga.refreshDirectoryDetails({ files }, translateError) { throw SmbLibraryException.PathMissing(it) }
        assertEquals(cover.relativePath, PathCodec.page(manga.thumbnail_url!!).pagePath)
        assertEquals("Prior author", manga.author)
        assertTrue(manga.initialized)
        val lookup = PathCodec.coverLookupUrl(BOOK)
        resolveDirectoryCover(lookup, { files }, { throw SmbLibraryException.FileRemoved(it) }) {
            PageResponseFactory.fromBytes(lookup, "image/png", byteArrayOf(1))
        }.use { assertEquals("image/png", it.body.contentType().toString()) }
    }

    @Test
    fun malformedXmlDoesNotPartiallyApplyOrBreakCoverAndPages() {
        val xml = entry("ComicInfo.xml")
        val cover = entry("cover.jpg")
        val page = entry("001.png")
        val files = listOf(xml, cover, page)
        val manga = manga().apply { title = "Previous title" }
        Directory(files, mapOf(xml.name to "<ComicInfo><Series>Partial</Series><Writer>")).refresh(manga)
        assertEquals("Previous title", manga.title)
        assertTrue(manga.initialized)
        assertEquals(cover.relativePath, PathCodec.page(manga.thumbnail_url!!).pagePath)
        assertEquals(listOf(page.relativePath), imagePageDescriptors(rootImageChapter(BOOK, files)!!, files).map { it.pagePath })
    }

    @Test
    fun blankAndUnknownFieldsPreserveExistingMetadata() {
        val manga = manga().apply {
            title = "Previous title"
            author = "Author"
            artist = "Artist"
            genre = "Genre"
            description = "Description"
            status = SManga.COMPLETED
        }
        for (statusValue in listOf("", "  ", "Unrecognized")) {
            val xml = entry("ComicInfo.xml")
            val contents = """
                <ComicInfo xmlns:ty="http://www.w3.org/2001/XMLSchema">
                  <Series> </Series><Title>Issue</Title><Writer/><Summary> </Summary><Inker> , , </Inker>
                  <Genre> </Genre><Tags/><ty:Categories> </ty:Categories>
                  <ty:PublishingStatusTachiyomi>$statusValue</ty:PublishingStatusTachiyomi>
                </ComicInfo>
            """.trimIndent()
            Directory(listOf(xml), mapOf(xml.name to contents)).refresh(manga)
            assertEquals("Previous title", manga.title)
            assertEquals("Author", manga.author)
            assertEquals("Artist", manga.artist)
            assertEquals("Genre", manga.genre)
            assertEquals("Description", manga.description)
            assertEquals(SManga.COMPLETED, manga.status)
        }
    }

    @Test
    fun statusUsesAllMihonValuesAndGenreDeduplicatesWholeFields() {
        val statuses = mapOf(
            "Ongoing" to SManga.ONGOING,
            "Completed" to SManga.COMPLETED,
            "Licensed" to SManga.LICENSED,
            "Publishing finished" to SManga.PUBLISHING_FINISHED,
            "Cancelled" to SManga.CANCELLED,
            "On hiatus" to SManga.ON_HIATUS,
            "Unknown" to SManga.UNKNOWN,
        )
        for ((value, expected) in statuses) {
            val manga = manga().apply { status = SManga.ONGOING }
            val xml = """
                <ComicInfo xmlns:ty="http://www.w3.org/2001/XMLSchema">
                  <Genre>Action, Drama</Genre><Tags>Action, Drama</Tags>
                  <ty:Categories>Drama</ty:Categories>
                  <ty:PublishingStatusTachiyomi>$value</ty:PublishingStatusTachiyomi>
                </ComicInfo>
            """.trimIndent()
            ComicInfo.read(xml.byteInputStream())!!.applyTo(manga)
            assertEquals(expected, manga.status)
            assertEquals("Action, Drama, Drama", manga.genre)
        }
    }

    @Test
    fun dtdAndExternalEntitiesAreRejected() {
        val xmls = listOf(
            """<!DOCTYPE ComicInfo SYSTEM "file:///never-open-this.dtd"><ComicInfo/>""",
            """<!DOCTYPE ComicInfo [<!ENTITY external SYSTEM "file:///never-open-this.txt">]><ComicInfo><Series>&external;</Series></ComicInfo>""",
            """<!DOCTYPE ComicInfo [<!ENTITY internal "value">]><ComicInfo><Series>&internal;</Series></ComicInfo>""",
        )
        xmls.forEach { assertNull(ComicInfo.read(it.byteInputStream())) }
    }

    @Test
    fun unsupportedSaxSettingsDoNotPreventParsingAndResolverStillRejectsExternalEntities() {
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
        val attempts = mutableListOf<String>()
        var resolverCalled = false
        val reader = object : XMLFilterImpl(parser.xmlReader) {
            override fun setFeature(name: String, value: Boolean) {
                attempts += name
                throw SAXNotRecognizedException(name)
            }

            override fun setProperty(name: String, value: Any?) {
                attempts += name
                throw SAXNotSupportedException(name)
            }

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource? {
                resolverCalled = true
                return super.resolveEntity(publicId, systemId)
            }
        }
        val manga = manga()
        ComicInfo.read("<ComicInfo><Series>Parsed</Series></ComicInfo>".byteInputStream(), reader)!!.applyTo(manga)
        assertEquals("Parsed", manga.title)
        assertEquals(4, attempts.distinct().size)
        val external = """<!DOCTYPE ComicInfo SYSTEM "file:///never-open-this.dtd"><ComicInfo/>"""
        assertNull(ComicInfo.read(external.byteInputStream(), reader))
        assertTrue(resolverCalled)
    }

    @Test
    fun xmlOpenFailureStillRefreshesCoverAndPreservesAllMetadata() {
        val xml = entry("ComicInfo.xml")
        val cover = entry("cover.jpg", 9, 81)
        val errors = listOf(
            SmbLibraryException.AccessDenied(xml.relativePath, IOException()),
            SmbLibraryException.Timeout(SocketTimeoutException()),
        )
        for (error in errors) {
            val manga = mangaWithMetadata().apply { initialized = true }
            manga.refreshDirectoryDetails({ listOf(xml, cover) }, translateError) {
                assertEquals(xml.relativePath, it)
                throw error
            }
            assertStoredDetailsAndUpdatedCover(manga, cover)
            assertTrue(manga.initialized)
        }
    }

    @Test
    fun xmlTimeoutLeavesNewEntryUninitializedUntilSuccessfulRetry() {
        val xml = entry("ComicInfo.xml")
        val cover = entry("cover.jpg", 9, 81)
        val files = listOf(xml, cover)
        val manga = manga().apply { title = " " }
        manga.refreshDirectoryDetails({ files }, translateError) {
            assertEquals(xml.relativePath, it)
            throw SmbLibraryException.Timeout(SocketTimeoutException())
        }
        val coverUrl = manga.thumbnail_url!!
        assertEquals(cover.relativePath, PathCodec.page(coverUrl).pagePath)
        assertFalse(manga.initialized)
        assertEquals(" ", manga.title)
        assertNull(manga.author)

        Directory(files, mapOf(xml.name to "<ComicInfo><Writer>Ada</Writer></ComicInfo>")).refresh(manga)
        assertTrue(manga.initialized)
        assertEquals(BOOK, manga.title)
        assertEquals("Ada", manga.author)
        assertEquals(coverUrl, manga.thumbnail_url)
    }

    @Test
    fun xmlStreamIoFailureStillRefreshesCoverAndDoesNotApplyPartialMetadata() {
        val xml = entry("ComicInfo.xml")
        val cover = entry("cover.jpg", 9, 81)
        val manga = mangaWithMetadata()
        val prefix = "<ComicInfo><Series>Partial</Series><Writer>Partial</Writer>".byteInputStream()
        val stream = object : InputStream() {
            override fun read(): Int = prefix.read().takeIf { it >= 0 } ?: throw IOException("Interrupted during XML read")
        }
        var closed = false
        manga.refreshDirectoryDetails({ listOf(xml, cover) }, translateError) {
            RemoteFileHandle(it, stream, listOf(AutoCloseable { closed = true }))
        }
        assertTrue(closed)
        assertStoredDetailsAndUpdatedCover(manga, cover)
        assertFalse(manga.initialized)
    }

    @Test
    fun smbImageInterceptorReportsSmbFailureAsIOException() {
        val timeout = SmbLibraryException.Timeout(SocketTimeoutException())
        val url = PathCodec.coverLookupUrl(BOOK)
        val client = OkHttpClient.Builder().addInterceptor {
            smbImageResponse {
                resolveDirectoryCover(it.request().url.toString(), { throw timeout }, { error("No file open expected") }) {
                    error("No placeholder expected")
                }
            }
        }.build()
        val error = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(url).build()).execute().close()
        }
        assertSame(timeout, error.cause)
        assertEquals(timeout.message, error.message)
    }

    @Test
    fun transientListingAndXmlOpenErrorsDoNotClearDetailsOrReturnMissingCover() {
        val manga = manga().apply {
            thumbnail_url = "https://example.org/previous.jpg"
            author = "Prior author"
        }
        val timeout = SmbLibraryException.Timeout(SocketTimeoutException())
        assertThrows(SmbLibraryException.Timeout::class.java) {
            manga.refreshDirectoryDetails({ throw timeout }, translateError) { error("No listing") }
        }
        assertThrows(SmbLibraryException.Timeout::class.java) {
            resolveDirectoryCover(PathCodec.coverLookupUrl(BOOK), { throw timeout }, { error("No listing") }) {
                error("Timeout is not a missing cover")
            }
        }
        val files = listOf(entry("ComicInfo.xml"), entry("cover.jpg"))
        assertThrows(SmbLibraryException.AuthenticationFailed::class.java) {
            manga.refreshDirectoryDetails({ files }, translateError) { throw SmbLibraryException.AuthenticationFailed(IOException()) }
        }
        assertThrows(SmbLibraryException.AuthenticationFailed::class.java) {
            manga.refreshDirectoryDetails({ files }, translateError) {
                throw SMBApiException(NtStatus.STATUS_LOGON_FAILURE.value, SMB2MessageCommandCode.SMB2_READ, IOException())
            }
        }
        assertEquals("Prior author", manga.author)
        assertEquals("https://example.org/previous.jpg", manga.thumbnail_url)
        assertFalse(manga.initialized)
    }

    @Test
    fun rootOnlyCoverCreatesNoEmptyChapterAndUnchangedRootChapterKeepsLegacyUrl() {
        val cover = entry("COVER.jpg", 25, 500)
        assertNull(rootImageChapter(BOOK, listOf(cover)))
        val pages = listOf(entry("001.png", 10, 200), entry("002.png", 11, 300), cover)
        val legacyUrl = "https://smb.library.local/chapter?manga=Works+%26+Art&type=root&path=&size=46&mtime=500"
        val root = rootImageChapter(BOOK, pages)!!
        assertEquals(legacyUrl, PathCodec.chapterUrl(root))
        val readable = imagePageDescriptors(PathCodec.chapter(legacyUrl), pages)
        assertEquals(listOf("$BOOK/001.png", "$BOOK/002.png"), readable.map { it.pagePath })
        val legacyCoverUrl = "https://smb.library.local/page?manga=Works+%26+Art&chapter=&type=remote&path=Works+%26+Art%2FCOVER.jpg&index=2&size=25&mtime=500"
        assertEquals(cover.relativePath, PathCodec.page(legacyCoverUrl).pagePath)
    }

    @Test
    fun chapterDirectoryAndArchiveCoverRemainReadable() {
        val folder = "$BOOK/Chapter 1"
        val dirChapter = ChapterDescriptor(BOOK, ChapterType.ImageDirectory, folder, "Chapter 1", 0, 0)
        val page = RemoteEntry("$folder/cover.jpg", "cover.jpg", false, 1, 1)
        assertEquals(listOf(page.relativePath), imagePageDescriptors(dirChapter, listOf(page)).map { it.pagePath })

        val tempDir = Files.createTempDirectory("smb-cover-test").toFile()
        val zip = tempDir.resolve("chapter.cbz")
        try {
            ZipOutputStream(zip.outputStream()).use {
                it.putNextEntry(ZipEntry("cover.jpg"))
                it.write(1)
                it.closeEntry()
            }
            val cache = ArchiveCache(SmbRepository(), { Long.MAX_VALUE })
            assertEquals(listOf("cover.jpg"), cache.listImageEntries(zip, "$BOOK/Chapter 2.cbz").map { it.name })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun manga(): SManga = listMangaFolders(MangaSort.DEFAULT, { listOf(folder(BOOK)) }, ::TestManga).single()

    private fun folder(name: String) = RemoteEntry(name, name, true, 0, 0)

    private fun mangaWithMetadata() = manga().apply {
        title = "Book title"
        author = "Author"
        artist = "Artist"
        genre = "Genre"
        description = "Description"
        status = SManga.COMPLETED
        thumbnail_url = "https://example.org/previous.jpg"
    }

    private fun assertStoredDetailsAndUpdatedCover(manga: SManga, cover: RemoteEntry) {
        assertEquals("Book title", manga.title)
        assertEquals("Author", manga.author)
        assertEquals("Artist", manga.artist)
        assertEquals("Genre", manga.genre)
        assertEquals("Description", manga.description)
        assertEquals(SManga.COMPLETED, manga.status)
        val page = PathCodec.page(manga.thumbnail_url!!)
        assertEquals(cover.relativePath, page.pagePath)
        assertEquals(cover.lastModifiedMillis, page.lastModifiedMillis)
    }

    private fun entry(name: String, size: Long = 10, mtime: Long = 20, directory: Boolean = false) =
        RemoteEntry("$BOOK/$name", name, directory, size, mtime)

    private class Directory(
        private val files: List<RemoteEntry>,
        private val contents: Map<String, String> = emptyMap(),
        private val roots: List<RemoteEntry> = emptyList(),
    ) {
        val listed = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()

        fun list(path: String): List<RemoteEntry> {
            listed += path
            if (path.isEmpty()) return roots
            assertEquals(BOOK, path)
            return files
        }

        fun open(path: String): RemoteFileHandle {
            opened += path
            val file = files.single { it.relativePath == path }
            val stream = contents.getValue(file.name).byteInputStream()
            return RemoteFileHandle(path, stream, listOf(stream, AutoCloseable { closed += path }))
        }

        fun refresh(manga: SManga) = manga.refreshDirectoryDetails(::list, translateError, ::open)
    }

    private class TestManga : SManga {
        override lateinit var url: String
        override lateinit var title: String
        override var artist: String? = null
        override var author: String? = null
        override var description: String? = null
        override var genre: String? = null
        override var status = SManga.UNKNOWN
        override var thumbnail_url: String? = null
        override var update_strategy = UpdateStrategy.ALWAYS_UPDATE
        override var initialized = false
    }

    companion object {
        private const val BOOK = "Works & Art"
        private val translateError = SmbRepository()::translate
    }
}
