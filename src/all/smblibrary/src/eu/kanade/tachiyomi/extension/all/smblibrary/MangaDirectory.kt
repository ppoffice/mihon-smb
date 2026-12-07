package eu.kanade.tachiyomi.extension.all.smblibrary

import com.hierynomus.mssmb2.SMBApiException
import eu.kanade.tachiyomi.source.model.SManga
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.io.IOException

internal fun listMangaFolders(
    sort: MangaSort,
    list: (String) -> List<RemoteEntry>,
    createManga: () -> SManga,
): List<SManga> {
    val rootEntries = list("")
    val entries = buildList {
        addAll(rootEntries.filter { it.isDirectory })
        RootFilesManga.listingEntry(rootEntries)?.let(::add)
    }
    return MangaListingSorter.sorted(entries, sort).map { entry ->
        createManga().apply { setListingEntry(entry) }
    }
}

private fun SManga.setListingEntry(entry: RemoteEntry) {
    title = entry.name
    url = if (entry.isDirectory) PathCodec.mangaUrl(entry.relativePath) else PathCodec.rootFilesMangaUrl()
    status = SManga.UNKNOWN
    initialized = !entry.isDirectory
    thumbnail_url = if (entry.isDirectory) PathCodec.coverLookupUrl(entry.relativePath) else BundledCover.URL
}

internal fun SManga.refreshRootFilesDetails() {
    title = RootFilesManga.TITLE
    description = "Files stored directly in the SMB root. PDF reading is not supported yet."
    status = SManga.UNKNOWN
    initialized = true
    thumbnail_url = BundledCover.URL
}

internal fun SManga.refreshDirectoryDetails(
    list: (String) -> List<RemoteEntry>,
    translateError: (String, Throwable) -> SmbLibraryException,
    openFile: (String) -> RemoteFileHandle,
) {
    val mangaPath = PathCodec.mangaPath(url)
    val entries = list(mangaPath)
    val cover = entries.firstOrNull { it.isCoverFile() }?.coverDescriptor(mangaPath)
    val baseTitle = title.takeIf { it.isNotBlank() } ?: mangaPath.substringAfterLast('/')
    try {
        val comicInfo = entries.firstOrNull { !it.isDirectory && it.name.equals("ComicInfo.xml", ignoreCase = true) }
            ?.let { entry ->
                ifPresent {
                    try {
                        openFile(entry.relativePath).use { ComicInfo.read(it.inputStream) }
                    } catch (e: SMBApiException) {
                        throw translateError(entry.relativePath, e)
                    }
                }
            }
        title = baseTitle
        comicInfo?.applyTo(this)
        initialized = true
    } catch (e: SmbLibraryException.AuthenticationFailed) {
        throw e
    } catch (_: SmbLibraryException) {
    } catch (_: IOException) {
    }
    thumbnail_url = cover?.let(PathCodec::pageUrl)
        ?: thumbnail_url?.takeIf { it.isRealCover(mangaPath) }
        ?: BundledCover.URL
}

internal inline fun smbImageResponse(load: () -> Response): Response = try {
    load()
} catch (e: SmbLibraryException) {
    throw IOException(e.message, e)
}

internal fun resolveDirectoryCover(
    url: String,
    list: (String) -> List<RemoteEntry>,
    openFile: (String) -> RemoteFileHandle,
    placeholder: () -> Response,
): Response {
    val mangaPath = PathCodec.mangaPath(url)
    val cover = list(mangaPath).firstOrNull { it.isCoverFile() }?.coverDescriptor(mangaPath) ?: return placeholder()
    val handle = ifPresent { openFile(cover.pagePath) } ?: return placeholder()
    return PageResponseFactory.fromRemoteFile(url, cover, handle)
}

private inline fun <T> ifPresent(load: () -> T): T? = try {
    load()
} catch (_: SmbLibraryException.PathMissing) {
    null
} catch (_: SmbLibraryException.FileRemoved) {
    null
}

private fun String.isRealCover(mangaPath: String): Boolean {
    val httpUrl = toHttpUrlOrNull()
        ?: return startsWith('/') || startsWith("file:///") || startsWith("content://")
    if (httpUrl.host != BundledCover.HOST) return true
    if (httpUrl.encodedPath != "/page") return false
    val page = runCatching { PathCodec.page(this) }.getOrNull() ?: return false
    // A versioned URL for the cover just confirmed missing is not a usable fallback.
    return page.type != PageType.RemoteImage || page.pagePath.substringBeforeLast('/') != mangaPath ||
        !page.pagePath.substringAfterLast('/').isCoverName()
}

private fun RemoteEntry.coverDescriptor(mangaPath: String) = PageDescriptor(
    type = PageType.RemoteImage,
    mangaPath = mangaPath,
    chapterPath = "",
    pagePath = relativePath,
    index = 0,
    size = size,
    lastModifiedMillis = lastModifiedMillis,
)

private fun String.isCoverName() = equals("cover.jpg", ignoreCase = true)

private fun RemoteEntry.isCoverFile() = !isDirectory && name.isCoverName()

private fun RemoteEntry.isImage() = !isDirectory && ContentDetector.isSupportedImage(name)

internal fun rootImageChapter(mangaPath: String, entries: List<RemoteEntry>): ChapterDescriptor? {
    val images = entries.filter { it.isImage() }
    if (images.none { !it.isCoverFile() }) return null
    // Keep the old root chapter URL, whose size and mtime included the cover.
    return ChapterDescriptor(
        mangaPath = mangaPath,
        type = ChapterType.RootImages,
        chapterPath = "",
        name = "本卷",
        size = images.sumOf { it.size.coerceAtLeast(0L) },
        lastModifiedMillis = images.maxOf { it.lastModifiedMillis },
    )
}

internal fun imagePageDescriptors(chapter: ChapterDescriptor, entries: List<RemoteEntry>): List<PageDescriptor> = NaturalSort.sortedBy(
    entries.filter { it.isImage() && (chapter.type != ChapterType.RootImages || !it.isCoverFile()) },
) { it.name }.mapIndexed { index, entry ->
    PageDescriptor(
        type = PageType.RemoteImage,
        mangaPath = chapter.mangaPath,
        chapterPath = chapter.chapterPath,
        pagePath = entry.relativePath,
        index = index,
        size = entry.size,
        lastModifiedMillis = entry.lastModifiedMillis,
    )
}
