package dev.cubewhy.freefilemanager.vfs

import dev.cubewhy.freefilemanager.archive.ArchiveBackend
import dev.cubewhy.freefilemanager.archive.ArchiveEntryInfo
import dev.cubewhy.freefilemanager.archive.ArchivePasswordCancelledException
import dev.cubewhy.freefilemanager.archive.ArchivePasswordManager
import dev.cubewhy.freefilemanager.archive.ArchivePasswordRequiredException
import dev.cubewhy.freefilemanager.archive.ArchiveRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

class UnsafeArchiveException(message: String) : SecurityException(message)

class ArchiveVfsProvider(
    private val vfsManager: VfsManager,
    private val archiveRegistry: ArchiveRegistry,
    private val cacheDir: File
) : VfsProvider {

    override val scheme: String = VfsUri.SCHEME_ARCHIVE

    private data class ParsedArchiveUri(
        val hostUri: VfsUri,
        val innerPath: String
    )

    data class CachedArchiveEntries(
        val size: Long,
        val lastModified: Long,
        val entries: List<ArchiveEntryInfo>
    )

    private val entryCache = ConcurrentHashMap<VfsUri, CachedArchiveEntries>()

    private fun validateEntryPath(rawPath: String) {
        if (rawPath.contains('\u0000')) {
            throw UnsafeArchiveException("Unsafe archive: null byte detected in entry path")
        }
        if (rawPath.contains('\\')) {
            throw UnsafeArchiveException("Unsafe archive: backslash separator in \"$rawPath\"")
        }
        if (rawPath.startsWith('/') || WINDOWS_DRIVE_PREFIX.containsMatchIn(rawPath)) {
            throw UnsafeArchiveException("Unsafe archive: absolute entry path \"$rawPath\"")
        }
        if (rawPath.split('/').any { it == ".." }) {
            throw UnsafeArchiveException("Unsafe archive: path traversal detected in \"$rawPath\"")
        }
    }

    private fun validateInnerPath(rawInner: String) {
        if (rawInner.isEmpty()) return
        if (rawInner.contains('\u0000') || rawInner.contains('\\')) {
            throw UnsafeArchiveException("Unsafe archive path: \"$rawInner\"")
        }
        val trimmed = rawInner.trim('/')
        if (trimmed.isEmpty()) return
        if (WINDOWS_DRIVE_PREFIX.containsMatchIn(trimmed) ||
            trimmed.split('/').any { it == ".." }
        ) {
            throw UnsafeArchiveException("Unsafe archive: path traversal detected in \"$rawInner\"")
        }
    }

    private fun parse(uri: VfsUri): ParsedArchiveUri {
        val idx = uri.path.lastIndexOf(VfsUri.ARCHIVE_SEPARATOR)
        if (idx < 0) {
            throw IllegalArgumentException("Invalid archive URI: ${uri.toUriString()}")
        }
        val host = VfsUri.parse(uri.path.substring(0, idx))
        val rawInner = uri.path.substring(idx + VfsUri.ARCHIVE_SEPARATOR.length)
        validateInnerPath(rawInner)
        val inner = rawInner.trim('/')
        return ParsedArchiveUri(host, inner)
    }

    private fun requireBackend(hostUri: VfsUri, hostFile: File): ArchiveBackend {
        return archiveRegistry.resolveReadable(hostFile, hostUri.path)
            ?: throw UnsupportedOperationException("Unsupported archive format: ${hostUri.displayPath()}")
    }

    override fun isWritable(uri: VfsUri): Boolean {
        val parsed = parse(uri)
        if (parsed.hostUri.scheme != VfsUri.SCHEME_LOCAL) return false
        val file = File(parsed.hostUri.path)
        return file.canWrite() &&
                archiveRegistry.resolveReadable(file, parsed.hostUri.path)?.canModify(file) == true
    }

    private suspend fun resolveHostFile(hostUri: VfsUri): Pair<File, Boolean> {
        if (hostUri.scheme == VfsUri.SCHEME_LOCAL) {
            val direct = File(hostUri.path)
            if (direct.canRead()) return direct to false
        }
        val temp = withContext(Dispatchers.IO) {
            File.createTempFile("vfs_archive_", ".tmp", cacheDir)
        }
        try {
            vfsManager.openInputStream(hostUri).use { input ->
                FileOutputStream(temp).use { output -> input.copyTo(output) }
            }
            return temp to true
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    private suspend fun readAllEntries(hostUri: VfsUri): List<ArchiveEntryInfo> {
        val hostStat = runCatching { vfsManager.stat(hostUri) }.getOrNull()
        val cached = entryCache[hostUri]
        if (cached != null &&
            hostStat != null &&
            hostStat.size > 0L &&
            cached.size == hostStat.size &&
            cached.lastModified == hostStat.lastModified
        ) {
            return cached.entries
        }

        val archiveName = hostUri.displayPath().substringAfterLast('/')
        val (file, isTemp) = resolveHostFile(hostUri)
        return try {
            val backend = requireBackend(hostUri, file)
            val entries = withArchivePassword(hostUri, archiveName) { password ->
                backend.readEntries(file, archiveName, password)
            }
            // Validate all entries before caching or returning to prevent Zip-Slip
            entries.forEach { validateEntryPath(it.path) }

            if (hostStat != null && hostStat.size > 0L) {
                entryCache[hostUri] = CachedArchiveEntries(
                    size = hostStat.size,
                    lastModified = hostStat.lastModified,
                    entries = entries
                )
            }
            entries
        } finally {
            if (isTemp) file.delete()
        }
    }

    override suspend fun list(uri: VfsUri): List<VfsNode> = withContext(Dispatchers.IO) {
        val parsed = parse(uri)
        val entries = readAllEntries(parsed.hostUri)
        val prefix = if (parsed.innerPath.isEmpty()) "" else "${parsed.innerPath}/"
        val children = linkedMapOf<String, VfsNode>()

        for ((path, isDirectory, size, lastModified) in entries) {
            val clean = path.trim('/')
            if (clean.isEmpty()) continue
            if (prefix.isNotEmpty() && !clean.startsWith(prefix)) continue

            val relative = clean.removePrefix(prefix)
            if (relative.isEmpty()) continue

            val slashIndex = relative.indexOf('/')
            if (slashIndex >= 0) {
                val dirName = relative.substring(0, slashIndex)
                val childInner = if (prefix.isEmpty()) dirName else "$prefix$dirName"
                children.putIfAbsent(
                    dirName,
                    VfsNode(
                        uri = VfsUri.archive(parsed.hostUri, childInner),
                        name = dirName,
                        isDirectory = true,
                        size = 0L,
                        lastModified = lastModified
                    )
                )
            } else {
                val childInner = if (prefix.isEmpty()) relative else "$prefix$relative"
                val existing = children[relative]
                if (existing == null || !existing.isDirectory) {
                    children[relative] = VfsNode(
                        uri = VfsUri.archive(parsed.hostUri, childInner),
                        name = relative,
                        isDirectory = isDirectory,
                        size = if (isDirectory) 0L else size,
                        lastModified = lastModified
                    )
                }
            }
        }

        children.values.toList()
    }

    override suspend fun stat(uri: VfsUri): VfsNode? = withContext(Dispatchers.IO) {
        val parsed = parse(uri)
        if (parsed.innerPath.isEmpty()) {
            return@withContext VfsNode(uri = uri, name = "", isDirectory = true)
        }
        val allEntries = readAllEntries(parsed.hostUri)
        val exact = allEntries.firstOrNull { it.path.trim('/') == parsed.innerPath }
        if (exact != null) {
            return@withContext VfsNode(
                uri = uri,
                name = parsed.innerPath.substringAfterLast('/'),
                isDirectory = exact.isDirectory,
                size = if (exact.isDirectory) 0L else exact.size,
                lastModified = exact.lastModified
            )
        }
        val dirPrefix = "${parsed.innerPath}/"
        if (allEntries.any { it.path.trim('/').startsWith(dirPrefix) }) {
            return@withContext VfsNode(
                uri = uri,
                name = parsed.innerPath.substringAfterLast('/'),
                isDirectory = true
            )
        }
        null
    }

    override suspend fun exists(uri: VfsUri): Boolean = withContext(Dispatchers.IO) {
        val parsed = parse(uri)
        if (parsed.innerPath.isEmpty()) return@withContext vfsManager.exists(parsed.hostUri)
        val entries = readAllEntries(parsed.hostUri)
        val dirPrefix = "${parsed.innerPath}/"
        entries.any {
            val clean = it.path.trim('/')
            clean == parsed.innerPath || clean.startsWith(dirPrefix)
        }
    }

    override suspend fun openInputStream(uri: VfsUri): InputStream = withContext(Dispatchers.IO) {
        val parsed = parse(uri)
        val archiveName = parsed.hostUri.displayPath().substringAfterLast('/')
        val (file, isTemp) = resolveHostFile(parsed.hostUri)
        try {
            val backend = requireBackend(parsed.hostUri, file)
            val raw = withArchivePassword(parsed.hostUri, archiveName) { password ->
                backend.openEntryStream(file, parsed.innerPath, password)
            }
            if (!isTemp) return@withContext raw
            object : FilterInputStream(raw) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        file.delete()
                    }
                }
            }
        } catch (t: Throwable) {
            if (isTemp) file.delete()
            throw t
        }
    }

    override suspend fun openOutputStream(uri: VfsUri): OutputStream = withContext(Dispatchers.IO) {
        if (!isWritable(uri)) {
            throw UnsupportedOperationException("Archive format is read-only")
        }
        val parsed = parse(uri)
        val hostFile = File(parsed.hostUri.path)
        val backend = requireBackend(parsed.hostUri, hostFile)
        object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                backend.writeEntry(hostFile, parsed.innerPath, toByteArray())
                entryCache.remove(parsed.hostUri)
            }
        }
    }

    override suspend fun createFile(parent: VfsUri, name: String): VfsUri =
        withContext(Dispatchers.IO) {
            if (!isWritable(parent)) throw UnsupportedOperationException("Archive format is read-only")
            val target = resolve(parent, name)
            val parsed = parse(target)
            val hostFile = File(parsed.hostUri.path)
            val backend = requireBackend(parsed.hostUri, hostFile)
            backend.writeEntry(File(parsed.hostUri.path), parsed.innerPath, ByteArray(0))
            entryCache.remove(parsed.hostUri)
            target
        }

    override suspend fun createDirectory(parent: VfsUri, name: String): VfsUri =
        withContext(Dispatchers.IO) {
            if (!isWritable(parent)) throw UnsupportedOperationException("Archive format is read-only")
            val target = resolve(parent, name)
            val parsed = parse(target)
            val hostFile = File(parsed.hostUri.path)
            val backend = requireBackend(parsed.hostUri, hostFile)
            backend.createDirectory(File(parsed.hostUri.path), parsed.innerPath)
            entryCache.remove(parsed.hostUri)
            target
        }

    override suspend fun delete(uri: VfsUri) {
        withContext(Dispatchers.IO) {
            if (!isWritable(uri)) throw UnsupportedOperationException("Archive format is read-only")
            val parsed = parse(uri)
            val hostFile = File(parsed.hostUri.path)
            val backend = requireBackend(parsed.hostUri, hostFile)
            backend.deleteEntry(File(parsed.hostUri.path), parsed.innerPath)
            entryCache.remove(parsed.hostUri)
        }
    }

    override suspend fun diskUsage(uri: VfsUri): DiskUsage? =
        vfsManager.diskUsage(parse(uri).hostUri)

    override fun parentOf(uri: VfsUri): VfsUri? {
        val parsed = parse(uri)
        if (parsed.innerPath.isEmpty()) {
            return vfsManager.parentOf(parsed.hostUri)
        }
        val slash = parsed.innerPath.lastIndexOf('/')
        val parentInner = if (slash >= 0) parsed.innerPath.substring(0, slash) else ""
        return VfsUri.archive(parsed.hostUri, parentInner)
    }

    override fun resolve(parent: VfsUri, childName: String): VfsUri {
        validateEntryPath(childName)
        val parsed = parse(parent)
        val cleanChild = childName.trim('/')
        val childInner =
            if (parsed.innerPath.isEmpty()) cleanChild else "${parsed.innerPath}/$cleanChild"
        return VfsUri.archive(parsed.hostUri, childInner)
    }

    private suspend fun <T> withArchivePassword(
        hostUri: VfsUri,
        archiveName: String,
        block: suspend (password: String?) -> T
    ): T {
        var currentPassword = ArchivePasswordManager.getPassword(hostUri)
        var fromCache = currentPassword != null

        while (true) {
            try {
                val result = block(currentPassword)
                if (currentPassword != null && !fromCache) {
                    ArchivePasswordManager.rememberPassword(hostUri, currentPassword)
                }
                return result
            } catch (e: ArchivePasswordRequiredException) {
                val rejected = currentPassword
                if (fromCache) {
                    ArchivePasswordManager.forgetPassword(hostUri)
                    fromCache = false
                }
                val entered = ArchivePasswordManager.requestPassword(
                    hostUri = hostUri,
                    archiveName = archiveName,
                    wrongPassword = e.wrongPassword,
                    rejectedPassword = rejected
                ) ?: throw ArchivePasswordCancelledException()
                currentPassword = entered
                fromCache = false
            }
        }
    }

    companion object {
        private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:")
    }
}