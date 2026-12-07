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
        val mangas = discoverMangaFolders(list = remote::list).toMangaList(MangaSort.DEFAULT, ::TestManga)
        assertEquals(3, mangas.size)
        assertTrue(mangas.none { it.initialized })
        val manga = mangas.single { it.url == PathCodec.mangaUrl(BOOK) }
        assertEquals(listOf("", BOOK, "Another work", "Third work"), remote.listed)
        assertTrue(remote.opened.isEmpty())
        resolveDirectoryCover(manga.thumbnail_url!!, remote::list, remote::open) {
            error("A listed cover must not use a placeholder")
        }.use { response ->
            assertEquals("image/jpeg", response.body.contentType().toString())
            assertEquals("jpg", response.body.string())
        }
        assertEquals(listOf("", BOOK, "Another work", "Third work", BOOK), remote.listed)
        assertEquals(listOf(cover.relativePath), remote.opened)
        assertEquals(remote.opened, remote.closed)
    }

    @Test
    fun discoveryFindsMarkedWorksAndKeepsUnmarkedSiblingsAndWholeBranches() {
        val listed = mutableListOf<String>()
        val tree = mapOf(
            "" to listOf(folder("Author"), folder("No markers")),
            "Author" to listOf(folder("Author/With cover"), folder("Author/With XML"), folder("Author/Unmarked")),
            "Author/With cover" to listOf(file("Author/With cover/CoVeR.JpG"), folder("Author/With cover/Volume")),
            "Author/With XML" to listOf(file("Author/With XML/COMICINFO.XML")),
            "Author/Unmarked" to listOf(folder("Author/Unmarked/Chapter")),
            "Author/Unmarked/Chapter" to listOf(file("Author/Unmarked/Chapter/1.jpg")),
            "No markers" to listOf(folder("No markers/Work")),
            "No markers/Work" to listOf(file("No markers/Work/1.jpg")),
        )
        val mangas = discover(tree, listed, MangaSettings(discoveryDepth = 8))
        assertEquals(
            setOf("Author/With cover", "Author/With XML", "Author/Unmarked", "No markers"),
            mangas.map { PathCodec.mangaPath(it.url) }.toSet(),
        )
        assertTrue(mangas.none { it.initialized })
        mangas.forEach { assertEquals(PathCodec.coverLookupUrl(PathCodec.mangaPath(it.url)), it.thumbnail_url) }
        assertEquals(tree.keys, listed.toSet())
        assertEquals(listed.toSet().size, listed.size)
    }

    @Test
    fun discoveryFindsWorkBelowGroupAndAuthor() {
        val tree = mapOf(
            "" to listOf(folder("Group")),
            "Group" to listOf(folder("Group/Author")),
            "Group/Author" to listOf(folder("Group/Author/Work")),
            "Group/Author/Work" to listOf(file("Group/Author/Work/ComicInfo.xml")),
        )
        assertEquals("Group/Author/Work", PathCodec.mangaPath(discover(tree).single().url))
    }

    @Test
    fun discoveryOffListsOnlyTheRootAndReturnsItsDirectFolders() {
        val listed = mutableListOf<String>()
        val tree = mapOf(
            "" to listOf(folder("Author"), folder("Another author")),
            "Author" to listOf(folder("Author/Marked")),
            "Author/Marked" to listOf(file("Author/Marked/cover.jpg")),
        )
        val settings = MangaSettings(discoveryDepth = MangaSettings.DISCOVERY_OFF)
        assertEquals(setOf("Author", "Another author"), discover(tree, listed, settings).map { PathCodec.mangaPath(it.url) }.toSet())
        assertEquals(listOf(""), listed)
    }

    @Test
    fun depthTwoReadsSecondLevelMarkersButDoesNotListDescendants() {
        val marked = "Author/Marked"
        val fallback = "Author/Fallback"
        val deeper = "$fallback/Chapter"
        val tree = mapOf(
            "" to listOf(folder("Author")),
            "Author" to listOf(folder(marked), folder(fallback)),
            marked to listOf(file("$marked/cover.jpg")),
            fallback to listOf(folder(deeper)),
            deeper to listOf(file("$deeper/ComicInfo.xml")),
        )
        val listed = mutableListOf<String>()
        val mangas = discover(tree, listed, MangaSettings(discoveryDepth = 2))
        assertEquals(setOf(marked, fallback), mangas.map { PathCodec.mangaPath(it.url) }.toSet())
        assertEquals(listOf("", "Author", marked, fallback), listed)
    }

    @Test
    fun defaultDepthThreeKeepsUnmarkedBranchWhenOnlyAFourthLevelWorkIsMarked() {
        val work = "Group/Section/Author/Work"
        val tree = mapOf(
            "" to listOf(folder("Group")),
            "Group" to listOf(folder("Group/Section")),
            "Group/Section" to listOf(folder("Group/Section/Author")),
            "Group/Section/Author" to listOf(folder(work)),
            work to listOf(file("$work/ComicInfo.xml")),
        )
        val listed = mutableListOf<String>()
        val defaults = MangaSettings()
        assertEquals(3, defaults.discoveryDepth)
        assertTrue(defaults.readComicInfo)
        assertTrue(defaults.useCover)
        assertEquals("Group", PathCodec.mangaPath(discover(tree, listed).single().url))
        assertEquals(listOf("", "Group", "Group/Section", "Group/Section/Author"), listed)
    }

    @Test
    fun configuredRootMarkersDoNotStopDiscoveryAndOthersIsUnchanged() {
        val tree = mapOf(
            "" to listOf(file("CoVeR.JPG"), file("ComicInfo.xml"), file("Loose.cbz"), folder("Author")),
            "Author" to listOf(folder("Author/Work")),
            "Author/Work" to listOf(file("Author/Work/cover.jpg")),
        )
        val mangas = discover(tree)
        val work = mangas.single { !PathCodec.isRootFilesManga(it.url) }
        val others = mangas.single { PathCodec.isRootFilesManga(it.url) }
        assertEquals("Author/Work", PathCodec.mangaPath(work.url))
        assertEquals("others", others.title)
        assertTrue(others.initialized)
        assertEquals(BundledCover.URL, others.thumbnail_url)
        assertEquals(listOf("Loose.cbz"), RootFilesManga.archiveChapters(tree.getValue("")).map { it.chapterPath })
    }

    @Test
    fun depthLimitDoesNotExpandAnUnmarkedTreeButProvidesFallbackInAnExpandedTree() {
        val paths = (1..9).runningFold("") { path, depth -> listOf(path, "d$depth").filter { it.isNotEmpty() }.joinToString("/") }
        val tree = paths.zipWithNext().associate { (parent, child) -> parent to listOf(folder(child)) }
        val listed = mutableListOf<String>()
        val settings = MangaSettings(discoveryDepth = 8)
        assertEquals(paths[1], PathCodec.mangaPath(discover(tree, listed, settings).single().url))
        assertEquals(paths.take(9), listed)

        val marked = "${paths[1]}/Marked"
        val expandedTree = tree + mapOf(
            paths[1] to (tree.getValue(paths[1]) + folder(marked)),
            marked to listOf(file("$marked/cover.jpg")),
        )
        listed.clear()
        assertEquals(setOf(marked, paths[8]), discover(expandedTree, listed, settings).map { PathCodec.mangaPath(it.url) }.toSet())
        assertEquals(paths.take(9) + marked, listed)
    }

    @Test
    fun inaccessibleChildDirectoriesAreSkippedWhenASeparateMarkerExpandsTheirParent() {
        val blocked = "Author/Blocked"
        val errors = listOf(
            directoryAccessDenied(blocked, NtStatus.STATUS_ACCESS_DENIED.value),
            SmbLibraryException.PathMissing(blocked),
            SmbLibraryException.FileRemoved(blocked),
        )
        for (error in errors) {
            val discovered = discoverMangaFolders { path ->
                when (path) {
                    "" -> listOf(folder("Author"))
                    "Author" -> listOf(folder(blocked), folder("Author/Marked"))
                    "Author/Marked" -> listOf(file("Author/Marked/cover.jpg"))
                    blocked -> throw error
                    else -> error("Unexpected directory: $path")
                }
            }
            assertEquals(listOf("Author/Marked"), discovered.map { it.relativePath })
        }
    }

    @Test
    fun deniedTopLevelDirectoryRemainsVisibleAsAManga() {
        val blocked = "Blocked"
        val discovered = discoverMangaFolders { path ->
            when (path) {
                "" -> listOf(folder(blocked), folder("Marked"))
                "Marked" -> listOf(file("Marked/cover.jpg"))
                blocked -> throw directoryAccessDenied(blocked, NtStatus.STATUS_ACCESS_DENIED.value)
                else -> error("Unexpected directory: $path")
            }
        }
        assertEquals(listOf(blocked, "Marked"), discovered.map { it.relativePath })
    }

    @Test
    fun deniedChapterDoesNotSplitAnUnmarkedSeries() {
        val blocked = "Series/Chapter 2"
        val discovered = discoverMangaFolders { path ->
            when (path) {
                "" -> listOf(folder("Series"))
                "Series" -> listOf(folder("Series/Chapter 1"), folder(blocked))
                "Series/Chapter 1" -> listOf(file("Series/Chapter 1/001.jpg"))
                blocked -> throw directoryAccessDenied(blocked, NtStatus.STATUS_ACCESS_DENIED.value)
                else -> error("Unexpected directory: $path")
            }
        }
        assertEquals(listOf("Series"), discovered.map { it.relativePath })
    }

    @Test
    fun sessionExpiredStatusTranslatedAsAccessDeniedStillAbortsDiscovery() {
        val expired = directoryAccessDenied("Interrupted", 0xC000035CL) // STATUS_NETWORK_SESSION_EXPIRED
        val exception = assertThrows(SmbLibraryException.AccessDenied::class.java) {
            discoverMangaFolders { path ->
                when (path) {
                    "" -> listOf(folder("Marked"), folder("Interrupted"))
                    "Marked" -> listOf(file("Marked/cover.jpg"))
                    "Interrupted" -> throw expired
                    else -> error("Unexpected directory: $path")
                }
            }
        }
        assertSame(expired, exception)
    }

    @Test
    fun directoryTimeoutAbortsDiscoveryInsteadOfReturningAPartialList() {
        val timeout = SmbLibraryException.Timeout(SocketTimeoutException())
        val failure = assertThrows(SmbLibraryException.Timeout::class.java) {
            discoverMangaFolders { path ->
                when (path) {
                    "" -> listOf(folder("Marked"), folder("Interrupted"))
                    "Marked" -> listOf(file("Marked/cover.jpg"))
                    "Interrupted" -> throw timeout
                    else -> error("Unexpected directory: $path")
                }
            }
        }
        assertSame(timeout, failure)
    }

    @Test
    fun expandedParentsWithDirectImagesOrArchivesKeepTheirLegacyWorkAndChapterPaths() {
        val legacyWorkUrl = "https://smb.library.local/manga?path=Author"
        val direct = file("Author/001.jpg").copy(size = 16, lastModifiedMillis = 60)
        val children = listOf(folder("Author/Work").copy(lastModifiedMillis = 22), direct)
        val tree = mapOf(
            "" to listOf(folder("Author"), folder("Archive author")),
            "Author" to children,
            "Author/Work" to listOf(file("Author/Work/cover.jpg")),
            "Archive author" to listOf(folder("Archive author/Work"), file("Archive author/Loose.CBZ")),
            "Archive author/Work" to listOf(file("Archive author/Work/ComicInfo.xml")),
        )
        val mangas = discover(tree)
        assertEquals(
            setOf("Author", "Author/Work", "Archive author", "Archive author/Work"),
            mangas.map { PathCodec.mangaPath(it.url) }.toSet(),
        )
        val parent = PathCodec.mangaPath(mangas.single { it.url == legacyWorkUrl }.url)
        val rootUrl = "https://smb.library.local/chapter?manga=Author&type=root&path=&size=16&mtime=60"
        assertEquals(rootUrl, PathCodec.chapterUrl(rootImageChapter(parent, tree.getValue(parent))!!))
        val childUrl = "https://smb.library.local/chapter?manga=Author&type=dir&path=Author%2FWork&size=0&mtime=22"
        val folder = children.single { it.isDirectory }
        val child = ChapterDescriptor(parent, ChapterType.ImageDirectory, folder.relativePath, folder.name, folder.size, folder.lastModifiedMillis)
        val childPages = imagePageDescriptors(child, tree.getValue(child.chapterPath))
        assertEquals("Author/Work/cover.jpg", childPages.single().pagePath)
        assertEquals(childUrl, PathCodec.chapterUrl(child))
    }

    @Test
    fun othersListingIsInitializedAndDetailsStayUnchanged() {
        val remote = Directory(emptyList(), roots = listOf(RemoteEntry("Loose.cbz", "Loose.cbz", false, 1, 1)))
        val others = discoverMangaFolders(list = remote::list).toMangaList(MangaSort.DEFAULT, ::TestManga).single()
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
    fun pngCoverAloneMarksTheWorkAndIsServedByLookupAndDetails() {
        val parent = "Author"
        val work = "$parent/$BOOK"
        val cover = file("$work/Cover.PNG").copy(size = 3, lastModifiedMillis = 123)
        val tree = mapOf("" to listOf(folder(parent)), parent to listOf(folder(work)), work to listOf(cover))
        val manga = discover(tree).single()
        assertEquals(work, PathCodec.mangaPath(manga.url))
        assertFalse(manga.initialized)
        val lookup = manga.thumbnail_url!!
        val opened = mutableListOf<String>()
        val open: (String) -> RemoteFileHandle = { path ->
            opened += path
            val image = "png".byteInputStream()
            RemoteFileHandle(path, image, listOf(image))
        }
        resolveDirectoryCover(lookup, tree::getValue, open) { error("Expected a real cover") }.use {
            assertEquals("image/png", it.body.contentType().toString())
            assertEquals("png", it.body.string())
        }
        assertEquals(listOf(cover.relativePath), opened)

        manga.refreshDirectoryDetails(tree::getValue, translateError) { error("Detail refresh should not open the cover") }
        val page = PathCodec.page(manga.thumbnail_url!!)
        assertEquals(cover.relativePath, page.pagePath)
        assertEquals(cover.size, page.size)
        assertEquals(cover.lastModifiedMillis, page.lastModifiedMillis)
        assertNull(rootImageChapter(work, tree.getValue(work)))
    }

    @Test
    fun comicInfoOffIgnoresItsMarkerAndPreservesDetailsWithoutOpeningXml() {
        val xml = entry("ComicInfo.xml")
        val settings = MangaSettings(readComicInfo = false)
        val work = "Author/$BOOK"
        val tree = mapOf("" to listOf(folder("Author")), "Author" to listOf(folder(work)), work to listOf(file("$work/ComicInfo.xml")))
        assertEquals("Author", PathCodec.mangaPath(discover(tree, settings = settings).single().url))

        val manga = mangaWithMetadata()
        manga.refreshDirectoryDetails({ listOf(xml) }, translateError, settings) { error("ComicInfo is disabled") }
        assertEquals("Book title", manga.title)
        assertEquals("Author", manga.author)
        assertEquals("Artist", manga.artist)
        assertEquals("Genre", manga.genre)
        assertEquals("Description", manga.description)
        assertEquals(SManga.COMPLETED, manga.status)

        val fresh = manga().apply { title = " " }
        fresh.refreshDirectoryDetails({ listOf(xml) }, translateError, settings) { error("ComicInfo is disabled") }
        assertEquals(BOOK, fresh.title)
    }

    @Test
    fun coverOffUsesLegacyListingAndRootPagesAndKeepsRealThumbnailUrls() {
        val settings = MangaSettings(useCover = false)
        val work = "Author/$BOOK"
        val tree = mapOf("" to listOf(folder("Author")), "Author" to listOf(folder(work)), work to listOf(file("$work/cover.png")))
        val listing = discover(tree, settings = settings).single()
        assertEquals("Author", PathCodec.mangaPath(listing.url))
        assertEquals(BundledCover.URL, listing.thumbnail_url)
        assertFalse(listing.initialized)

        val cover = entry("cover.png", 25, 500)
        val page = entry("001.png", 10, 200)
        val files = listOf(cover, page)
        val enabled = rootImageChapter(BOOK, files)!!
        val disabled = rootImageChapter(BOOK, files, useCover = false)!!
        val legacyUrl = "https://smb.library.local/chapter?manga=Works+%26+Art&type=root&path=&size=35&mtime=500"
        assertEquals(legacyUrl, PathCodec.chapterUrl(enabled))
        assertEquals(legacyUrl, PathCodec.chapterUrl(disabled))
        assertEquals(listOf(page.relativePath), imagePageDescriptors(enabled, files).map { it.pagePath })
        assertEquals(listOf(page.relativePath, cover.relativePath), imagePageDescriptors(disabled, files, useCover = false).map { it.pagePath })
        assertEquals(cover.relativePath, imagePageDescriptors(rootImageChapter(BOOK, listOf(cover), useCover = false)!!, listOf(cover), useCover = false).single().pagePath)

        val manga = manga()
        Directory(files).refresh(manga)
        val storedCover = manga.thumbnail_url!!
        assertEquals(cover.relativePath, PathCodec.page(storedCover).pagePath)
        manga.refreshDirectoryDetails({ files }, translateError, settings) { error("Should not open the cover") }
        assertEquals(storedCover, manga.thumbnail_url)
    }

    @Test
    fun coverLookupThrowsIOExceptionWhenCoverImagesAreDisabled() {
        val lookupUrl = PathCodec.coverLookupUrl(BOOK)
        assertThrows(IOException::class.java) {
            resolveDirectoryCover(lookupUrl, { error("Should not list the directory") }, { error("Should not open a cover") }, useCover = false) {
                error("Should not return a cacheable placeholder")
            }
        }
    }

    @Test
    fun coverPriorityIsTheSameInLookupAndDetailsRegardlessOfListingOrder() {
        val cases = listOf(
            Triple(listOf(entry("cover.PNG"), entry("cover.jpg")), "cover.jpg", "image/jpeg"),
            Triple(listOf(entry("cover.gif"), entry("cover.webp")), "cover.webp", "image/webp"),
        )
        for ((covers, preferred, mimeType) in cases) {
            for (listing in listOf(covers, covers.reversed())) {
                val remote = Directory(listing, mapOf(preferred to "img"))
                val manga = manga()
                resolveDirectoryCover(manga.thumbnail_url!!, remote::list, remote::open) { error("Expected a real cover") }.use {
                    assertEquals(mimeType, it.body.contentType().toString())
                }
                remote.refresh(manga)
                assertEquals(entry(preferred).relativePath, PathCodec.page(manga.thumbnail_url!!).pagePath)
                assertEquals(listOf(entry(preferred).relativePath), remote.opened)
            }
        }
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
    fun rootChapterFiltersEveryCoverFormatWithoutChangingItsLegacyUrl() {
        val png = entry("cover.PNG", 25, 500)
        val gif = entry("cover.gif", 8, 400)
        val page = entry("001.png", 10, 200)
        val ordinaryImage = entry("cover.final.webp", 4, 300)
        val files = listOf(png, gif, page, ordinaryImage)
        val chapter = rootImageChapter(BOOK, files)!!
        val legacyUrl = "https://smb.library.local/chapter?manga=Works+%26+Art&type=root&path=&size=47&mtime=500"
        assertEquals(legacyUrl, PathCodec.chapterUrl(chapter))
        assertEquals(listOf(page.relativePath, ordinaryImage.relativePath), imagePageDescriptors(chapter, files).map { it.pagePath })
        assertNull(rootImageChapter(BOOK, listOf(png, gif)))
    }

    @Test
    fun chapterDirectoryAndArchiveCoverRemainReadable() {
        val folder = "$BOOK/Chapter 1"
        val dirChapter = ChapterDescriptor(BOOK, ChapterType.ImageDirectory, folder, "Chapter 1", 0, 0)
        val covers = listOf("cover.jpg", "cover.png")
        val pages = covers.map { file("$folder/$it") }
        assertEquals(pages.map { it.relativePath }, imagePageDescriptors(dirChapter, pages).map { it.pagePath })

        val tempDir = Files.createTempDirectory("smb-cover-test").toFile()
        val zip = tempDir.resolve("chapter.cbz")
        try {
            ZipOutputStream(zip.outputStream()).use {
                for (cover in covers) {
                    it.putNextEntry(ZipEntry(cover))
                    it.write(1)
                    it.closeEntry()
                }
            }
            val cache = ArchiveCache(SmbRepository(), { Long.MAX_VALUE })
            assertEquals(covers, cache.listImageEntries(zip, "$BOOK/Chapter 2.cbz").map { it.name })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun discover(
        tree: Map<String, List<RemoteEntry>>,
        listed: MutableList<String> = mutableListOf(),
        settings: MangaSettings = MangaSettings(),
    ): List<SManga> =
        discoverMangaFolders(settings) { path ->
            listed += path
            tree.getValue(path)
        }.toMangaList(MangaSort.DEFAULT, ::TestManga, settings.useCover)

    private fun manga(): SManga = discover(mapOf("" to listOf(folder(BOOK)), BOOK to emptyList())).single()

    private fun folder(path: String) = RemoteEntry(path, path.substringAfterLast('/'), true, 0, 0)

    private fun file(path: String) = RemoteEntry(path, path.substringAfterLast('/'), false, 0, 0)

    private fun directoryAccessDenied(path: String, status: Long) =
        SmbLibraryException.AccessDenied(path, SMBApiException(status, SMB2MessageCommandCode.SMB2_QUERY_DIRECTORY, IOException()))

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
            if (path != BOOK && roots.any { it.relativePath == path }) return emptyList()
            assertEquals(BOOK, path)
            return files
        }

        fun open(path: String): RemoteFileHandle {
            opened += path
            val file = files.single { it.relativePath == path }
            val stream = contents.getValue(file.name).byteInputStream()
            return RemoteFileHandle(path, stream, listOf(stream, AutoCloseable { closed += path }))
        }

        fun refresh(manga: SManga) = manga.refreshDirectoryDetails(::list, translateError, openFile = ::open)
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
