package eu.kanade.tachiyomi.extension.all.smblibrary

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import eu.kanade.tachiyomi.source.model.SManga
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import java.io.IOException

private const val MAX_MANGA_DEPTH = 8
private val COVER_EXTENSION_PRIORITY = listOf("jpg", "jpeg", "png", "webp", "gif")

internal fun discoverMangaFolders(list: (String) -> List<RemoteEntry>): List<RemoteEntry> {
    val rootEntries = list("")
    return buildList {
        rootEntries.filter { it.isDirectory }.forEach { folder ->
            val branch = discoverManga(folder, depth = 1, list)
            if (branch?.expand == true) addAll(branch.entries) else add(folder)
        }
        RootFilesManga.listingEntry(rootEntries)?.let(::add)
    }
}

internal fun List<RemoteEntry>.toMangaList(sort: MangaSort, createManga: () -> SManga): List<SManga> = MangaListingSorter.sorted(this, sort).map { entry ->
    createManga().apply { setListingEntry(entry) }
}

private class MangaBranch(val expand: Boolean, val entries: List<RemoteEntry>)

private fun discoverManga(
    folder: RemoteEntry,
    depth: Int,
    list: (String) -> List<RemoteEntry>,
): MangaBranch? {
    // Fallback entries are only displayed individually if a marker triggers expansion.
    if (depth == MAX_MANGA_DEPTH) return MangaBranch(false, listOf(folder))
    val entries = try {
        list(folder.relativePath)
    } catch (e: SmbLibraryException.AccessDenied) {
        if ((e.cause as? SMBApiException)?.statusCode != NtStatus.STATUS_ACCESS_DENIED.value) throw e
        return null
    } catch (_: SmbLibraryException.PathMissing) {
        return null
    } catch (_: SmbLibraryException.FileRemoved) {
        return null
    }
    if (entries.any { it.isCoverFile() || it.isComicInfoFile() }) return MangaBranch(true, listOf(folder))

    val children = entries.filter { it.isDirectory }
    val discovered = children.map { discoverManga(it, depth + 1, list) }
    if (discovered.all { it?.entries.isNullOrEmpty() }) return MangaBranch(false, emptyList())

    return MangaBranch(
        expand = discovered.any { it?.expand == true },
        entries = buildList {
            if (entries.any { it.isImage() || (!it.isDirectory && ContentDetector.isArchive(it.name)) }) add(folder)
            children.forEachIndexed { index, child ->
                val branch = discovered[index] ?: return@forEachIndexed
                addAll(branch.entries.ifEmpty { listOf(child) })
            }
        },
    )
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
    val cover = entries.selectCover()?.coverDescriptor(mangaPath)
    val baseTitle = title.takeIf { it.isNotBlank() } ?: mangaPath.substringAfterLast('/')
    try {
        val comicInfo = entries.firstOrNull { it.isComicInfoFile() }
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
    val cover = list(mangaPath).selectCover()?.coverDescriptor(mangaPath) ?: return placeholder()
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

private fun String.isCoverName() = substringBeforeLast('.').equals("cover", ignoreCase = true) && ContentDetector.isSupportedImage(this)

private fun RemoteEntry.isCoverFile() = !isDirectory && name.isCoverName()

private fun List<RemoteEntry>.selectCover(): RemoteEntry? = asSequence()
    .filter { it.isCoverFile() }
    .minWithOrNull(
        compareBy<RemoteEntry> {
            COVER_EXTENSION_PRIORITY.indexOf(ContentDetector.extension(it.name)).takeIf { it >= 0 } ?: Int.MAX_VALUE
        }.thenBy { ContentDetector.extension(it.name) }
            .thenBy { it.name },
    )

private fun RemoteEntry.isComicInfoFile() = !isDirectory && name.equals("ComicInfo.xml", ignoreCase = true)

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
