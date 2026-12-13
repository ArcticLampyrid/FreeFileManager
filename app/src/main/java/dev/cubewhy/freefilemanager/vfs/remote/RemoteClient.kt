package dev.cubewhy.freefilemanager.vfs.remote

import dev.cubewhy.freefilemanager.vfs.DiskUsage
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

data class RemoteEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long = 0L,
    val lastModified: Long = 0L,
    val mode: Int? = null,
    val owner: String = "",
    val symlinkTarget: String? = null,
    val isBrokenSymlink: Boolean = false
)

data class RemoteSearchHit(
    val relativePath: String,
    val isDirectory: Boolean,
    val matchLineNumber: Int? = null,
    val matchPreview: String? = null
)

interface RemoteClient : Closeable {
    suspend fun testConnection()
    suspend fun list(relativePath: String): List<RemoteEntry>
    suspend fun stat(relativePath: String): RemoteEntry?
    suspend fun exists(relativePath: String): Boolean
    suspend fun openInputStream(relativePath: String): InputStream
    suspend fun openOutputStream(relativePath: String): OutputStream
    suspend fun createFile(relativePath: String)
    suspend fun createDirectory(relativePath: String)
    suspend fun delete(relativePath: String)
    suspend fun rename(oldRelativePath: String, newRelativePath: String): Boolean
    suspend fun diskUsage(relativePath: String): DiskUsage? = null

    suspend fun chmod(relativePath: String, mode: Int, recursive: Boolean) {
        throw UnsupportedOperationException("Changing permissions is not supported on this protocol")
    }

    suspend fun readLink(relativePath: String): String? = null

    suspend fun createSymlink(linkRelativePath: String, targetPath: String) {
        throw UnsupportedOperationException("Symbolic links are not supported on this protocol")
    }

    suspend fun calculateChecksum(
        relativePath: String,
        algorithm: dev.cubewhy.freefilemanager.util.ChecksumAlgorithm
    ): String? = null

    /**
     * Copy using the protocol
     *
     * Return true when success, return false when unsupported
     * */
    suspend fun copyServerSide(
        sourceRelativePath: String,
        destinationRelativePath: String,
        recursive: Boolean = false
    ): Boolean = false

    fun supportsRemoteSearch(): Boolean = false

    /**
     * Stream search matches via remote command execution.
     * Return false if remote search is unavailable so VfsSearchEngine falls back to generic traversal.
     */
    suspend fun searchRemote(
        relativePath: String,
        request: dev.cubewhy.freefilemanager.search.SearchRequest,
        onHit: suspend (RemoteSearchHit) -> Unit
    ): Boolean = false
}

internal fun combineRemotePath(basePath: String, relativePath: String): String {
    val cleanBase = basePath.trim().replace('\\', '/').trim('/')
    val cleanRel = relativePath.trim().replace('\\', '/').trim('/')
    return when {
        cleanBase.isEmpty() && cleanRel.isEmpty() -> "/"
        cleanBase.isEmpty() -> "/$cleanRel"
        cleanRel.isEmpty() -> "/$cleanBase"
        else -> "/$cleanBase/$cleanRel"
    }
}