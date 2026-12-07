# SMB Library

SMB Library is a Mihon/Tachiyomi-compatible source extension that reads manga directly from an SMB2/SMB3 share.

## Architecture

- `SmbLibrary.kt`: source entry point, preferences, Mihon model mapping.
- `SmbRepository.kt`: SMB connection, directory enumeration, metadata and remote streams.
- `ContentDetector.kt`: image/archive detection and ZIP entry filtering.
- `ArchiveCache.kt`: sequential ZIP/CBZ download, fingerprint validation, local reading and LRU cleanup.
- `BundledCover.kt`: bundled placeholder image exposed through the source's intercepted HTTP client.
- `PathCodec.kt`: reversible internal identifiers without credentials.
- `PageResponseFactory.kt`: OkHttp responses backed by SMB or local ZIP streams.

## Supported Formats

- Image folders: `.jpg`, `.jpeg`, `.png`, `.webp`, `.gif`
- Archives: `.zip`, `.cbz`

RAR/CBR, PDF, EPUB, 7z, nested archives, metadata scraping and cover generation are intentionally out of scope for the first phase.

## Mapping Rules

- Discovery starts below the configured SMB root and stops where a direct cover image or `ComicInfo.xml` is found (case-insensitive), if enabled. The depth limit is inclusive: the root's direct subfolders are depth 1. Unmarked branches without discovered works remain grouped into one manga, even if they have no readable chapters.
- Inaccessible or missing subfolders are skipped when their parent is expanded. An inaccessible top-level folder still appears as a manga.
- An expanded folder with its own readable images or ZIP/CBZ stays in the list with its original chapters. If a series folder is unmarked but its chapter folders have cover or XML markers, those chapters can appear as individual manga.
- Loose `.zip`, `.cbz`, and `.pdf` files in the SMB root are grouped into a virtual manga named `others`; its modification time is the newest matching file.
- Manga can be sorted by natural name or SMB last-modified time, in ascending or descending order. The default is last modified descending (newest first).
- Direct image subfolders under a manga folder become chapters.
- `.zip` and `.cbz` files directly under a manga folder become chapters.
- Root-level ZIP/CBZ files become chapters inside `others`. Root-level PDFs affect the virtual manga timestamp but remain hidden until PDF rendering is implemented.
- Images directly under a manga folder become one virtual chapter named `本卷`, excluding all cover files. Those files still contribute to the legacy chapter URL's size and modification time. Cover filenames in chapter subfolders and archives remain readable pages.
- Non-image files and unsupported archive formats are ignored.

## Covers

The browse list uses directory listings only; it does not open covers, XML, or archives. A thumbnail request loads a direct file named `cover` with a supported image extension (case-insensitive), or returns the bundled placeholder. When several covers exist, JPG takes precedence over JPEG, PNG, WebP, and GIF in that order; any other supported extensions follow alphabetically. Details read the direct `ComicInfo.xml` and version the selected cover URL using its size and modification time.

## Build

```bash
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew src:all:smblibrary:assembleDebug
```

## ZIP/CBZ Cache

The first open downloads the complete ZIP/CBZ to the app's private cache using one sequential SMB stream. Page enumeration waits for that transfer, so the reader never stops after a few pages to perform another SMB random read. Unchanged archives are reused by a fingerprint of SMB location, relative path, size, and modification time.

Downloads use temporary files, storage sync, atomic replacement, and one striped lock per archive key. LRU cleanup defaults to 2048 MiB and can be set from 128 to 32768 MiB with `Archive cache size (MiB)`. Archives larger than the configured limit remain usable; older cache entries are removed first.

## SMB Settings

- Host
- Port, default `445`
- Share
- Root path
- Username
- Password
- Domain, optional
- Connection timeout
- Archive cache size in MiB, default `2048`
- Manga discovery depth: `Off (legacy)` or `2` through `8`, default `3`. Off lists only the configured root and treats every direct subfolder as a manga.
- Read ComicInfo.xml, enabled by default. Turning it off skips metadata loading and ignores `ComicInfo.xml` during discovery.
- Use cover images, enabled by default. Turning it off ignores cover markers, keeps existing real thumbnail URLs, and treats top-level cover images as regular pages. Toggling this setting changes the `本卷` page count: a cover-only `本卷` can appear or disappear, and saved page positions shift when a cover sorts before the current page.

Credentials are read only from Android preferences. Passwords are password-input fields and are never logged or encoded into manga/chapter/page URLs.

## Security Notes

Internal IDs encode only relative paths and fingerprints. Decoded paths reject absolute paths, empty path elements and `..` traversal. The placeholder route serves only the bundled PNG through the source's private OkHttp interceptor. The extension does not write to the NAS.

## Future Work

PDF, EPUB and RAR/CBR support should be added behind `ContentDetector` and page-provider style helpers. ZIP cache behavior remains isolated in `ArchiveCache`.

The extension uses library version `1.4` to retain compatibility with Tachiyomi forks that do not support the `1.6` source API.
