package eu.kanade.tachiyomi.extension.all.smblibrary

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import rx.Observable
import rx.schedulers.Schedulers

@Source
abstract class SmbLibrary :
    HttpSource(),
    ConfigurableSource,
    UnmeteredSource {
    override val supportsLatest = false

    override val client = network.client.newBuilder()
        .addInterceptor(::interceptSmbImage)
        .build()

    private val repository = SmbRepository()
    private val mangaListing = MangaListing(repository::browse)
    private val preferences: SharedPreferences by getPreferencesLazy {
        registerOnSharedPreferenceChangeListener(mangaListing.preferenceChangeListener)
    }
    private val archiveCache = ArchiveCache(repository, ::archiveCacheMaxBytes)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val placeholderHtmlBytes by lazy { createPlaceholderHtml().toByteArray(Charsets.UTF_8) }
    private val placeholderDataUrl by lazy {
        "data:text/html;base64," + Base64.encodeToString(placeholderHtmlBytes, Base64.NO_WRAP)
    }

    override fun fetchPopularManga(page: Int): Observable<MangasPage> = Observable.fromCallable {
        MangasPage(listMangaFolders(MangaSort.DEFAULT, refresh = true), hasNextPage = false)
    }.subscribeOn(Schedulers.io())

    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> = Observable.fromCallable {
        val normalizedQuery = query.trim()
        val sort = filters.filterIsInstance<MangaSortFilter>().firstOrNull()?.selected ?: MangaSort.DEFAULT
        val mangas = listMangaFolders(sort, refresh = false)
            .filter { normalizedQuery.isEmpty() || it.title.contains(normalizedQuery, ignoreCase = true) }
        MangasPage(mangas, hasNextPage = false)
    }.subscribeOn(Schedulers.io())

    override fun getFilterList(): FilterList = FilterList(MangaSortFilter())

    override fun fetchLatestUpdates(page: Int): Observable<MangasPage> = Observable.just(MangasPage(emptyList(), false))

    override fun fetchMangaDetails(manga: SManga): Observable<SManga> = Observable.fromCallable {
        manga.apply {
            if (PathCodec.isRootFilesManga(url)) {
                refreshRootFilesDetails()
            } else {
                val config = currentConfig()
                refreshDirectoryDetails(
                    list = { repository.list(config, it) },
                    translateError = repository::translate,
                    settings = preferences.currentMangaSettings(),
                    openFile = { repository.openFile(config, it) },
                )
            }
        }
    }.subscribeOn(Schedulers.io())

    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> = Observable.fromCallable {
        chapterList(manga)
    }.subscribeOn(Schedulers.io())

    override fun fetchPageList(chapter: SChapter): Observable<List<Page>> = Observable.fromCallable {
        pageList(chapter)
    }.subscribeOn(Schedulers.io())

    override fun imageRequest(page: Page): Request = GET(page.imageUrl!!, headers)

    override fun getMangaUrl(manga: SManga): String = placeholderDataUrl

    override fun getChapterUrl(chapter: SChapter): String = placeholderDataUrl

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(textPreference(screen, PREF_HOST, "Host", "NAS hostname or IP address"))
        screen.addPreference(textPreference(screen, PREF_PORT, "Port", "445", defaultValue = "445", number = true))
        screen.addPreference(textPreference(screen, PREF_SHARE, "Share", "SMB share name"))
        screen.addPreference(textPreference(screen, PREF_ROOT, "Root path", "Path inside the share, can be empty"))
        screen.addPreference(textPreference(screen, PREF_USERNAME, "Username", "Can be empty for anonymous shares"))
        screen.addPreference(textPreference(screen, PREF_PASSWORD, "Password", "Not shown", password = true))
        screen.addPreference(textPreference(screen, PREF_DOMAIN, "Domain", "Optional domain or workgroup"))
        screen.addPreference(textPreference(screen, PREF_TIMEOUT, "Connection timeout (ms)", "10000", defaultValue = "10000", number = true))
        val depths = (2..MangaSettings.MAX_DEPTH).map(Int::toString).toTypedArray()
        screen.addPreference(
            ListPreference(screen.context).apply {
                key = PREF_DISCOVERY_DEPTH
                title = "Manga discovery depth"
                entries = arrayOf("Off (legacy)") + depths
                entryValues = arrayOf(MangaSettings.DISCOVERY_OFF.toString()) + depths
                setDefaultValue(MangaSettings.DEFAULT_DEPTH.toString())
                fun depthSummary(raw: String?): String {
                    val label = entries[findIndexOfValue(parseDiscoveryDepth(raw).toString())]
                    return "Folder levels below the root to search for a cover image or ComicInfo.xml. Off lists only the root's direct folders.\nCurrent: $label"
                }
                summary = depthSummary(preferences.getString(PREF_DISCOVERY_DEPTH, null))
                setOnPreferenceChangeListener { _, newValue ->
                    summary = depthSummary(newValue as String)
                    true
                }
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_READ_COMIC_INFO
                title = "Read ComicInfo.xml"
                summary = "Load manga metadata and use ComicInfo.xml for discovery"
                setDefaultValue(DEFAULT_MANGA_SETTINGS.readComicInfo)
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_USE_COVER
                title = "Use cover images"
                summary = "Use top-level cover images for discovery and thumbnails instead of treating them as pages"
                setDefaultValue(DEFAULT_MANGA_SETTINGS.useCover)
            },
        )
        screen.addPreference(
            textPreference(
                screen,
                PREF_ARCHIVE_CACHE_MIB,
                "Archive cache size (MiB)",
                "Local ZIP/CBZ cache; default 2048 MiB",
                defaultValue = "2048",
                number = true,
            ),
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                title = "Test connection"
                summary = "Checks Host, Port, Share and Root path"
                setOnPreferenceClickListener {
                    CoroutineScope(Dispatchers.IO).launch {
                        val message = try {
                            repository.testConnection(currentConfig())
                            "SMB connection succeeded."
                        } catch (e: Throwable) {
                            e.userMessage()
                        }
                        mainHandler.post {
                            Toast.makeText(screen.context, message, Toast.LENGTH_LONG).show()
                            isChecked = false
                        }
                    }
                    true
                }
            },
        )
    }

    private fun interceptSmbImage(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != BundledCover.HOST) {
            return chain.proceed(request)
        }

        return when (request.url.encodedPath) {
            BundledCover.PATH -> bundledCoverResponse(request)
            PathCodec.COVER_LOOKUP_PATH -> smbImageResponse {
                val config = currentConfig()
                resolveDirectoryCover(
                    url = request.url.toString(),
                    list = { repository.list(config, it) },
                    openFile = { repository.openFile(config, it) },
                    useCover = preferences.useCoverImages(),
                    placeholder = { bundledCoverResponse(request) },
                )
            }
            "/page" -> {
                val descriptor = PathCodec.page(request.url.toString())
                val config = currentConfig()
                when (descriptor.type) {
                    PageType.RemoteImage -> smbImageResponse {
                        val handle = repository.openFile(config, descriptor.pagePath)
                        PageResponseFactory.fromRemoteFile(request.url.toString(), descriptor, handle)
                    }
                    PageType.ArchiveEntry -> {
                        val fingerprint = archiveFingerprint(config, descriptor)
                        val file = archiveCache.getOrDownload(config, fingerprint)
                        val handle = archiveCache.openEntry(file, descriptor.pagePath, descriptor.chapterPath)
                        PageResponseFactory.fromZipEntry(request.url.toString(), descriptor, handle)
                    }
                }
            }
            else -> PageResponseFactory.fromBytes(
                url = request.url.toString(),
                mimeType = "text/html; charset=utf-8",
                bytes = placeholderHtmlBytes,
            )
        }
    }

    private fun bundledCoverResponse(request: Request): Response = PageResponseFactory.fromBytes(
        url = request.url.toString(),
        mimeType = "image/png",
        bytes = BundledCover.bytes,
    )

    private fun listMangaFolders(sort: MangaSort, refresh: Boolean): List<SManga> {
        val settings = preferences.currentMangaSettings()
        return mangaListing.entries(currentConfig(), refresh, settings).toMangaList(sort, SManga::create, settings.useCover)
    }

    internal class MangaListing(
        private val browse: (SmbConfig, DirectoryBrowser.() -> List<RemoteEntry>) -> List<RemoteEntry>,
        private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) {
        private class Discovery(
            val namespace: String,
            val preferenceRevision: Any,
            val settings: MangaSettings,
            val scannedAtMillis: Long,
            val entries: List<RemoteEntry>,
        )

        private val scanLock = Any()

        @Volatile
        private var cached: Discovery? = null

        // Connection settings not included in the archive namespace must invalidate discovery too.
        @Volatile
        private var preferenceRevision = Any()

        val preferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                null, PREF_USERNAME, PREF_PASSWORD, PREF_DOMAIN, PREF_TIMEOUT,
                PREF_DISCOVERY_DEPTH, PREF_READ_COMIC_INFO, PREF_USE_COVER,
                -> invalidate()
            }
        }

        fun invalidate() {
            preferenceRevision = Any()
        }

        fun entries(config: SmbConfig, refresh: Boolean, settings: MangaSettings = MangaSettings()): List<RemoteEntry> {
            val namespace = config.cacheNamespace
            val revision = preferenceRevision
            val initial = cached
            fun isFresh(snapshot: Discovery) = snapshot.namespace == namespace &&
                snapshot.preferenceRevision === revision && snapshot.settings == settings &&
                nowMillis() - snapshot.scannedAtMillis < DISCOVERY_TTL_MILLIS

            if (!refresh && initial != null && isFresh(initial)) return initial.entries
            return synchronized(scanLock) {
                val current = cached
                if (current != null && (!refresh || current !== initial) && isFresh(current)) {
                    return@synchronized current.entries
                }
                cached = null
                browse(config) { discoverMangaFolders(settings, ::list) }.also { entries ->
                    cached = Discovery(namespace, revision, settings, nowMillis(), entries)
                }
            }
        }
    }

    private fun chapterList(manga: SManga): List<SChapter> {
        val config = currentConfig()
        val chapters = if (PathCodec.isRootFilesManga(manga.url)) {
            RootFilesManga.archiveChapters(repository.list(config, ""))
        } else {
            val mangaPath = PathCodec.mangaPath(manga.url)
            val useCover = preferences.useCoverImages()
            repository.browse(config) {
                val entries = list(mangaPath)
                buildList {
                    rootImageChapter(mangaPath, entries, useCover)?.let(::add)

                    entries.filter { it.isDirectory }.forEach { folder ->
                        val childEntries = list(folder.relativePath)
                        if (childEntries.any { !it.isDirectory && ContentDetector.isSupportedImage(it.name) }) {
                            add(
                                ChapterDescriptor(
                                    mangaPath = mangaPath,
                                    type = ChapterType.ImageDirectory,
                                    chapterPath = folder.relativePath,
                                    name = folder.name,
                                    size = folder.size,
                                    lastModifiedMillis = folder.lastModifiedMillis,
                                ),
                            )
                        }
                    }

                    entries.filter { !it.isDirectory && ContentDetector.isArchive(it.name) }.forEach { archive ->
                        add(
                            ChapterDescriptor(
                                mangaPath = mangaPath,
                                type = ChapterType.Archive,
                                chapterPath = archive.relativePath,
                                name = archive.name,
                                size = archive.size,
                                lastModifiedMillis = archive.lastModifiedMillis,
                            ),
                        )
                    }
                }
            }
        }

        return NaturalSort.sortedBy(chapters) { it.name }.asReversed().map { descriptor ->
            SChapter.create().apply {
                name = descriptor.name
                url = PathCodec.chapterUrl(descriptor)
                date_upload = descriptor.lastModifiedMillis
            }
        }
    }

    private fun pageList(chapter: SChapter): List<Page> {
        val config = currentConfig()
        val descriptor = PathCodec.chapter(chapter.url)
        return when (descriptor.type) {
            ChapterType.RootImages -> imagePages(config, descriptor, descriptor.mangaPath)
            ChapterType.ImageDirectory -> imagePages(config, descriptor, descriptor.chapterPath)
            ChapterType.Archive -> archivePages(config, descriptor)
        }
    }

    private fun imagePages(config: SmbConfig, chapter: ChapterDescriptor, folderPath: String): List<Page> = imagePageDescriptors(chapter, repository.list(config, folderPath), preferences.useCoverImages()).map { descriptor ->
        Page(descriptor.index, imageUrl = PathCodec.pageUrl(descriptor))
    }

    private fun archivePages(config: SmbConfig, chapter: ChapterDescriptor): List<Page> {
        val fingerprint = ArchiveFingerprint(
            cacheNamespace = config.cacheNamespace,
            relativePath = chapter.chapterPath,
            size = chapter.size,
            lastModifiedMillis = chapter.lastModifiedMillis,
        )
        val archiveFile = archiveCache.getOrDownload(config, fingerprint)
        return archiveCache.listImageEntries(archiveFile, chapter.chapterPath).mapIndexed { index, entry ->
            val descriptor = PageDescriptor(
                type = PageType.ArchiveEntry,
                mangaPath = chapter.mangaPath,
                chapterPath = chapter.chapterPath,
                pagePath = entry.name,
                index = index,
                size = entry.size,
                lastModifiedMillis = entry.lastModifiedMillis,
                archiveSize = chapter.size,
                archiveLastModifiedMillis = chapter.lastModifiedMillis,
            )
            Page(index, imageUrl = PathCodec.pageUrl(descriptor))
        }
    }

    private fun currentConfig(): SmbConfig = SmbConfig(
        host = preferences.getString(PREF_HOST, "").orEmpty().trim().removePrefix("smb://").trim('/'),
        port = preferences.getString(PREF_PORT, "445").orEmpty().toIntOrNull() ?: 445,
        share = preferences.getString(PREF_SHARE, "").orEmpty().trim().trim('/'),
        rootPath = PathCodec.normalizeRoot(preferences.getString(PREF_ROOT, "").orEmpty()),
        username = preferences.getString(PREF_USERNAME, "").orEmpty(),
        password = preferences.getString(PREF_PASSWORD, "").orEmpty(),
        domain = preferences.getString(PREF_DOMAIN, "").orEmpty(),
        timeoutMillis = preferences.getString(PREF_TIMEOUT, "10000").orEmpty().toLongOrNull()
            ?.coerceIn(1000L, 120000L) ?: 10000L,
    )

    private fun archiveCacheMaxBytes(): Long = preferences.getString(PREF_ARCHIVE_CACHE_MIB, "2048")
        .orEmpty()
        .toLongOrNull()
        ?.coerceIn(MIN_ARCHIVE_CACHE_MIB, MAX_ARCHIVE_CACHE_MIB)
        ?.times(1024L * 1024L)
        ?: DEFAULT_ARCHIVE_CACHE_BYTES

    private fun archiveFingerprint(config: SmbConfig, descriptor: PageDescriptor): ArchiveFingerprint {
        if (descriptor.archiveSize > 0L && descriptor.archiveLastModifiedMillis > 0L) {
            return ArchiveFingerprint(
                cacheNamespace = config.cacheNamespace,
                relativePath = descriptor.chapterPath,
                size = descriptor.archiveSize,
                lastModifiedMillis = descriptor.archiveLastModifiedMillis,
            )
        }

        val archive = repository.metadata(config, descriptor.chapterPath)
        return ArchiveFingerprint(
            cacheNamespace = config.cacheNamespace,
            relativePath = archive.relativePath,
            size = archive.size,
            lastModifiedMillis = archive.lastModifiedMillis,
        )
    }

    private fun textPreference(
        screen: PreferenceScreen,
        key: String,
        title: String,
        summary: String,
        defaultValue: String = "",
        password: Boolean = false,
        number: Boolean = false,
    ): EditTextPreference = EditTextPreference(screen.context).apply {
        this.key = key
        this.title = title
        this.summary = if (password && preferences.getString(key, "").orEmpty().isNotEmpty()) {
            "Configured"
        } else {
            summary
        }
        dialogTitle = title
        setDefaultValue(defaultValue)
        if (password || number) {
            setOnBindEditTextListener {
                it.inputType = when {
                    password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    number -> InputType.TYPE_CLASS_NUMBER
                    else -> InputType.TYPE_CLASS_TEXT
                }
            }
        }
        setOnPreferenceChangeListener { preference, newValue ->
            preference.summary = if (password && (newValue as String).isNotEmpty()) "Configured" else summary
            true
        }
    }

    private fun createPlaceholderHtml(): String = """
        <!doctype html>
        <html>
        <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>SMB Library</title>
            <style>
                body {
                    margin: 0;
                    min-height: 100vh;
                    font-family: sans-serif;
                    background: #24524a;
                    color: #f4f1e8;
                    display: grid;
                    place-items: center;
                }
                main {
                    width: min(34rem, calc(100vw - 3rem));
                }
                h1 {
                    font-size: 2rem;
                    margin: 0 0 1rem;
                }
                p, li {
                    line-height: 1.55;
                }
                code {
                    background: rgba(255, 255, 255, 0.14);
                    border-radius: 4px;
                    padding: 0.1rem 0.3rem;
                }
            </style>
        </head>
        <body>
            <main>
                <h1>SMB Library</h1>
                <p>This source reads manga directly from an SMB2/SMB3 share. It does not provide a public website.</p>
                <p>Open the extension settings and configure:</p>
                <ul>
                    <li>Host and port</li>
                    <li>Share name</li>
                    <li>Root path inside the share</li>
                    <li>Username, password and optional domain</li>
                </ul>
                <p>Example: for <code>//nas/shared/dl</code>, use share <code>shared</code> and root path <code>dl</code>.</p>
            </main>
        </body>
        </html>
    """.trimIndent()

    private fun Throwable.userMessage(): String = when (this) {
        is SmbLibraryException -> message ?: "SMB Library error"
        else -> cause?.userMessage() ?: message ?: "SMB Library error"
    }

    override fun popularMangaRequest(page: Int): Request = GET(baseUrl, headers)
    override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
    override fun latestUpdatesRequest(page: Int): Request = GET(baseUrl, headers)
    override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException()
    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request = GET(baseUrl, headers)
    override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
    override fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException()
    override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException()
    override fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException()
    override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()

    companion object {
        private const val DISCOVERY_TTL_MILLIS = 5 * 60 * 1000L
        private const val PREF_HOST = "smb_host"
        private const val PREF_PORT = "smb_port"
        private const val PREF_SHARE = "smb_share"
        private const val PREF_ROOT = "smb_root"
        private const val PREF_USERNAME = "smb_username"
        private const val PREF_PASSWORD = "smb_password"
        private const val PREF_DOMAIN = "smb_domain"
        private const val PREF_TIMEOUT = "smb_timeout"
        private const val PREF_ARCHIVE_CACHE_MIB = "smb_archive_cache_mib"
        private const val MIN_ARCHIVE_CACHE_MIB = 128L
        private const val MAX_ARCHIVE_CACHE_MIB = 32768L
        private const val DEFAULT_ARCHIVE_CACHE_BYTES = 2L * 1024L * 1024L * 1024L
    }
}
