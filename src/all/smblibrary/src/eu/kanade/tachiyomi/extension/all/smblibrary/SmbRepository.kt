package eu.kanade.tachiyomi.extension.all.smblibrary

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.EnumSet
import java.util.concurrent.TimeUnit

class SmbRepository {
    private val sessions = SessionSlot<eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig, SharedShare>(
        open = ::openShare,
        isUsable = { it.isUsable },
        close = { it.close() },
        idleLimitNanos = TimeUnit.MILLISECONDS.toNanos(SESSION_IDLE_LIMIT_MILLIS),
    )

    fun testConnection(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig) {
        requireConfigured(config)
        withShare(config) { share ->
            val path = remotePath(config, "")
            try {
                share.list(path).take(1)
            } catch (e: Throwable) {
                throw translate(path, e)
            }
        }
    }

    fun list(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig, relativePath: String): List<RemoteEntry> = browse(config) { list(relativePath) }

    fun <T> browse(
        config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig,
        block: DirectoryBrowser.() -> T,
    ): T {
        requireConfigured(config)
        return withShare(config) { share ->
            DirectoryBrowser { relativePath -> listOnShare(config, share, relativePath) }.block()
        }
    }

    fun metadata(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig, relativePath: String): RemoteEntry {
        requireConfigured(config)
        val safeRelativePath = PathCodec.normalizeRelativePath(relativePath)
        return list(config, safeRelativePath.substringBeforeLast('/', ""))
            .firstOrNull { it.relativePath == safeRelativePath }
            ?: throw SmbLibraryException.FileRemoved(safeRelativePath)
    }

    fun openFile(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig, relativePath: String): RemoteFileHandle {
        requireConfigured(config)
        val safeRelativePath = PathCodec.normalizeRelativePath(relativePath)
        val path = remotePath(config, safeRelativePath)
        var retried = false
        while (true) {
            val lease = acquire(config, safeRelativePath)
            val file = try {
                lease.session.share.openFile(
                    path,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
            } catch (e: Throwable) {
                val broken = breaksSession(e)
                if (broken) lease.invalidate()
                lease.close()
                if (broken && lease.reused && !retried) {
                    retried = true
                    continue
                }
                throw translate(safeRelativePath, e)
            }
            return RemoteFileHandle(
                relativePath = safeRelativePath,
                inputStream = LeasedInputStream(file.inputStream, lease),
                closeables = listOf(AutoCloseable { closeFile(file, lease) }, lease),
            )
        }
    }

    /**
     * Runs [block] on the shared session; reruns it once on a fresh session when a reused one turns out to be dead,
     * so [block] must only read. Any transport error, including one request timing out, retires the session.
     */
    private fun <T> withShare(
        config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig,
        block: (DiskShare) -> T,
    ): T {
        val errorPath = config.rootPath.ifEmpty { "/" }
        var retried = false
        while (true) {
            val lease = acquire(config, errorPath)
            try {
                return block(lease.session.share)
            } catch (e: Throwable) {
                val broken = breaksSession(e)
                if (broken) lease.invalidate()
                if (broken && lease.reused && !retried) {
                    retried = true
                    continue
                }
                throw translate(errorPath, e)
            } finally {
                lease.close()
            }
        }
    }

    private fun acquire(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig, errorPath: String) = try {
        sessions.acquire(config)
    } catch (e: Throwable) {
        throw translate(errorPath, e)
    }

    private fun openShare(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig): SharedShare {
        val client = newClient(config)
        try {
            val connection = client.connect(config.host, config.port)
            val session = connection.authenticate(auth(config))
            return SharedShare(client, connection, session.connectShare(config.share) as DiskShare)
        } catch (e: Throwable) {
            closeQuietly(client)
            throw e
        }
    }

    // No socket read timeout: SMBJ's packet reader treats one as a fatal error and tears the shared
    // connection down after that much idle time. Every request still has its own timeout.
    private fun newClient(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig): SMBClient {
        val smbjConfig = SmbConfig.builder()
            .withTimeout(config.timeoutMillis, TimeUnit.MILLISECONDS)
            .build()
        return SMBClient(smbjConfig)
    }

    private fun closeFile(file: File, lease: SessionSlot<*, SharedShare>.Lease) {
        // A dead session would make the SMB2 CLOSE wait for the full timeout; dropping the connection releases the handle.
        if (lease.isBroken) return
        try {
            file.close()
        } catch (e: Throwable) {
            if (breaksSession(e)) lease.invalidate()
        }
    }

    private inner class LeasedInputStream(
        inputStream: InputStream,
        private val lease: SessionSlot<*, SharedShare>.Lease,
    ) : FilterInputStream(inputStream) {
        override fun read(): Int = guard { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = guard { super.read(b, off, len) }

        override fun skip(n: Long): Long = guard { super.skip(n) }

        // Bytes may already be with the caller, so a failure here is reported, never retried.
        private inline fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: Throwable) {
            if (breaksSession(e)) lease.invalidate()
            throw e
        }
    }

    private fun auth(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig): AuthenticationContext = AuthenticationContext(
        config.username,
        config.password.toCharArray(),
        config.domain.ifBlank { null },
    )

    private fun listOnShare(
        config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig,
        share: DiskShare,
        relativePath: String,
    ): List<RemoteEntry> {
        val safeRelativePath = PathCodec.normalizeRelativePath(relativePath, allowEmpty = true)
        val path = remotePath(config, safeRelativePath)
        try {
            return share.list(path)
                .asSequence()
                .filterNot { it.fileName == "." || it.fileName == ".." }
                .map { info ->
                    val childRelative = if (safeRelativePath.isEmpty()) {
                        PathCodec.normalizeRelativePath(info.fileName)
                    } else {
                        PathCodec.join(safeRelativePath, info.fileName)
                    }
                    RemoteEntry(
                        relativePath = childRelative,
                        name = info.fileName,
                        isDirectory = isDirectory(info.fileAttributes),
                        size = info.endOfFile,
                        lastModifiedMillis = info.lastWriteTime.toEpochMillis(),
                    )
                }
                .toList()
        } catch (e: Throwable) {
            throw translate(path, e)
        }
    }

    private fun requireConfigured(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig) {
        if (!config.isUsable) throw SmbLibraryException.NotConfigured()
    }

    private fun remotePath(config: eu.kanade.tachiyomi.extension.all.smblibrary.SmbConfig, relativePath: String): String {
        val root = PathCodec.normalizeRoot(config.rootPath)
        val relative = PathCodec.normalizeRelativePath(relativePath, allowEmpty = true)
        return when {
            root.isEmpty() -> relative
            relative.isEmpty() -> root
            else -> PathCodec.join(root, relative)
        }
    }

    private fun isDirectory(attributes: Long): Boolean = attributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L

    internal fun translate(path: String, throwable: Throwable): SmbLibraryException {
        if (throwable is SmbLibraryException) return throwable
        throwable.findCause<UnknownHostException>()?.let { return SmbLibraryException.HostUnreachable(it) }
        throwable.findCause<SocketTimeoutException>()?.let { return SmbLibraryException.Timeout(it) }
        throwable.findCause<ConnectException>()?.let { return SmbLibraryException.TcpConnectionFailed(it) }
        throwable.findCause<NoRouteToHostException>()?.let { return SmbLibraryException.TcpConnectionFailed(it) }
        throwable.findCause<SMBApiException>()?.let { return translateStatus(path, it) }
        return when (throwable) {
            is TransportException -> SmbLibraryException.TcpConnectionFailed(throwable)
            is IOException -> SmbLibraryException.ReadDisconnected(path, throwable)
            else -> SmbLibraryException.HostUnreachable(throwable)
        }
    }

    /** Whether [throwable] means the shared session or its connection can no longer be used (as opposed to e.g. a missing file). */
    internal fun breaksSession(throwable: Throwable): Boolean {
        if (throwable.findCause<TransportException>() != null) return true
        val status = throwable.findCause<SMBApiException>()?.status ?: return false
        return status == NtStatus.STATUS_NETWORK_SESSION_EXPIRED ||
            status == NtStatus.STATUS_USER_SESSION_DELETED ||
            status == NtStatus.STATUS_NETWORK_NAME_DELETED
    }

    private inline fun <reified T : Throwable> Throwable.findCause(): T? = generateSequence(this) { it.cause }
        .filterIsInstance<T>()
        .firstOrNull()

    private fun translateStatus(path: String, exception: SMBApiException): SmbLibraryException = when (exception.status.name) {
        "STATUS_LOGON_FAILURE",
        "STATUS_ACCOUNT_DISABLED",
        "STATUS_ACCOUNT_RESTRICTION",
        -> SmbLibraryException.AuthenticationFailed(exception)
        "STATUS_ACCESS_DENIED" -> SmbLibraryException.AccessDenied(path, exception)
        "STATUS_BAD_NETWORK_NAME" -> SmbLibraryException.ShareMissing(exception)
        "STATUS_OBJECT_NAME_NOT_FOUND",
        "STATUS_OBJECT_PATH_NOT_FOUND",
        "STATUS_NO_SUCH_FILE",
        -> SmbLibraryException.PathMissing(path, exception)
        "STATUS_SHARING_VIOLATION" -> SmbLibraryException.AccessDenied(path, exception)
        else -> SmbLibraryException.AccessDenied(path, exception)
    }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try {
            closeable?.close()
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val SESSION_IDLE_LIMIT_MILLIS = 60_000L
    }
}

private class SharedShare(
    private val client: SMBClient,
    private val connection: Connection,
    val share: DiskShare,
) {
    val isUsable: Boolean
        get() = connection.isConnected && share.isConnected

    // Forced: a graceful logoff waits for replies, which a dead connection never sends; the server drops the session with the socket.
    fun close() {
        try {
            connection.close(true)
        } finally {
            client.close()
        }
    }
}

class DirectoryBrowser internal constructor(
    private val lister: (String) -> List<RemoteEntry>,
) {
    fun list(relativePath: String): List<RemoteEntry> = lister(relativePath)
}

class RemoteFileHandle(
    val relativePath: String,
    val inputStream: InputStream,
    private val closeables: List<AutoCloseable?>,
) : Closeable {
    override fun close() {
        closeables.forEach {
            try {
                it?.close()
            } catch (_: Throwable) {
            }
        }
    }
}
