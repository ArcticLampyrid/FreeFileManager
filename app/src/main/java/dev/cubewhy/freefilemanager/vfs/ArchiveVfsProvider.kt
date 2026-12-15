package dev.cubewhy.freefilemanager.vfs

import dev.cubewhy.freefilemanager.archive.ArchiveBackend
import dev.cubewhy.freefilemanager.archive.ArchiveEntryInfo
import dev.cubewhy.freefilemanager.archive.ArchivePasswordCancelledException
import dev.cubewhy.freefilemanager.archive.ArchivePasswordManager
import dev.cubewhy.freefilemanager.archive.ArchivePasswordRequiredException
import dev.cubewhy.freefilemanager.archive.ArchiveRegistry
import dev.cubewhy.freefilemanager.archive.ArchiveUtils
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

    private data class ResolvedArchiveHost(
        val primaryFile: File,
        val backend: ArchiveBackend,
        val cleanup: () -> Unit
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
        if (!file.canWrite()) return false
        val backend = archiveRegistry.resolveReadable(file, parsed.hostUri.path) ?: return false
        if (backend.isPotentialSplitVolume(file.name)) {
            val siblings = file.parentFile?.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
            val volumes = runCatching { backend.resolveVolumeNames(file.name, siblings) }
                .getOrDefault(emptyList())
            if (volumes.size > 1) return false
        }
        return backend.canModify(file)
    }

    private suspend fun resolveArchiveHost(hostUri: VfsUri): ResolvedArchiveHost {
        val archiveName = hostUri.displayPath().substringAfterLast('/')
        val parentUri = vfsManager.parentOf(hostUri)
        val nameMatchedBackend = archiveRegistry.findReadableFor(archiveName)

        // Fast path for directly readable local archives (single or multi-volume)
        if (hostUri.scheme == VfsUri.SCHEME_LOCAL) {
            val directFile = File(hostUri.path)
            if (directFile.canRead()) {
                val backend = nameMatchedBackend ?: requireBackend(hostUri, directFile)
                if (!backend.isPotentialSplitVolume(archiveName)) {
                    return ResolvedArchiveHost(
                        primaryFile = directFile,
                        backend = backend,
                        cleanup = {}
                    )
                }
                val parentDir = directFile.parentFile
                val siblings = parentDir?.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
                val volumeNames = backend.resolveVolumeNames(archiveName, siblings)
                if (volumeNames.isEmpty()) {
                    return ResolvedArchiveHost(
                        primaryFile = directFile,
                        backend = backend,
                        cleanup = {}
                    )
                }
                val localVolumeFiles = volumeNames.map { File(parentDir, it) }
                if (localVolumeFiles.all { it.isFile && it.canRead() }) {
                    return ResolvedArchiveHost(
                        primaryFile = localVolumeFiles.first(),
                        backend = backend,
                        cleanup = {}
                    )
                }
            }
        }

        // Materialize host archive (and any sibling split volumes) into a temporary session directory
        val sessionDir = withContext(Dispatchers.IO) {
            File(cacheDir, "vfs_archive_${System.nanoTime()}").apply { mkdirs() }
        }
        try {
            val initialLocalFile = copyUriToFile(hostUri, File(sessionDir, archiveName.ifEmpty { "archive" }))
            val backend = nameMatchedBackend
                ?: findMagicBackendWithFirstVolumeFallback(hostUri, parentUri, initialLocalFile, sessionDir)
                ?: throw UnsupportedOperationException("Unsupported archive format: ${hostUri.displayPath()}")

            val volumeNames = if (backend.isPotentialSplitVolume(archiveName) && parentUri != null) {
                val siblings = runCatching { vfsManager.listLight(parentUri) }
                    .getOrDefault(emptyList())
                    .filter { !it.isDirectory && !it.isParentEntry }
                    .map { it.name }
                backend.resolveVolumeNames(archiveName, siblings)
            } else {
                emptyList()
            }

            if (volumeNames.isEmpty()) {
                return ResolvedArchiveHost(
                    primaryFile = initialLocalFile,
                    backend = backend,
                    cleanup = { sessionDir.deleteRecursively() }
                )
            }

            for (volName in volumeNames) {
                val destFile = File(sessionDir, volName)
                if (destFile.exists()) continue
                requireNotNull(parentUri) { "Parent directory unavailable for split volume: $volName" }
                val volUri = vfsManager.resolve(parentUri, volName)
                copyUriToFile(volUri, destFile)
            }

            return ResolvedArchiveHost(
                primaryFile = File(sessionDir, volumeNames.first()),
                backend = backend,
                cleanup = { sessionDir.deleteRecursively() }
            )
        } catch (t: Throwable) {
            sessionDir.deleteRecursively()
            throw t
        }
    }

    private suspend fun findMagicBackendWithFirstVolumeFallback(
        hostUri: VfsUri,
        parentUri: VfsUri?,
        localFile: File,
        sessionDir: File
    ): ArchiveBackend? {
        archiveRegistry.findReadableByMagic(localFile)?.let { return it }

        val archiveName = localFile.name
        val baseName = ArchiveUtils.stripNumericVolumeSuffix(archiveName) ?: return null
        if (parentUri == null) return null

        val firstVolNode = runCatching { vfsManager.listLight(parentUri) }
            .getOrDefault(emptyList())
            .firstOrNull { node ->
                !node.isDirectory &&
                        !node.isParentEntry &&
                        ArchiveUtils.stripNumericVolumeSuffix(node.name)
                            ?.equals(baseName, ignoreCase = true) == true &&
                        ArchiveUtils.parseNumericVolumeIndex(node.name) == 1
            }
            ?: return null

        val firstLocalFile = File(sessionDir, firstVolNode.name)
        if (!firstLocalFile.exists()) {
            copyUriToFile(firstVolNode.uri, firstLocalFile)
        }
        return archiveRegistry.findReadableByMagic(firstLocalFile)
    }

    private suspend fun copyUriToFile(sourceUri: VfsUri, destFile: File): File {
        withContext(Dispatchers.IO) {
            vfsManager.openInputStream(sourceUri).use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output, 64 * 1024)
                }
            }
        }
        return destFile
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
        val resolved = resolveArchiveHost(hostUri)
        return try {
            val entries = withArchivePassword(hostUri, archiveName) { password ->
                resolved.backend.readEntries(resolved.primaryFile, archiveName, password)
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
            resolved.cleanup()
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
        val resolved = resolveArchiveHost(parsed.hostUri)
        try {
            val raw = withArchivePassword(parsed.hostUri, archiveName) { password ->
                resolved.backend.openEntryStream(resolved.primaryFile, parsed.innerPath, password)
            }
            object : FilterInputStream(raw) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        resolved.cleanup()
                    }
                }
            }
        } catch (t: Throwable) {
            resolved.cleanup()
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