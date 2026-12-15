package dev.cubewhy.freefilemanager.vfs

import dev.cubewhy.freefilemanager.search.SearchProgressState
import dev.cubewhy.freefilemanager.search.SearchRequest
import dev.cubewhy.freefilemanager.task.ConflictSession
import dev.cubewhy.freefilemanager.task.ResolvedConflict
import dev.cubewhy.freefilemanager.util.ChecksumAlgorithm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream

data class AutoBackupPolicy(
    val enabled: Boolean = false,
    val includeRemote: Boolean = false
)

interface VfsProvider {
    val scheme: String
    fun isWritable(uri: VfsUri): Boolean
    fun supportsChmod(uri: VfsUri): Boolean = false
    suspend fun list(uri: VfsUri): List<VfsNode>
    suspend fun stat(uri: VfsUri): VfsNode?
    suspend fun exists(uri: VfsUri): Boolean
    suspend fun openInputStream(uri: VfsUri): InputStream
    suspend fun openOutputStream(uri: VfsUri): OutputStream
    suspend fun createFile(parent: VfsUri, name: String): VfsUri
    suspend fun createDirectory(parent: VfsUri, name: String): VfsUri
    suspend fun delete(uri: VfsUri)
    suspend fun moveDirect(source: VfsUri, targetParent: VfsUri, newName: String): Boolean = false
    suspend fun chmod(uri: VfsUri, mode: Int, recursive: Boolean) {
        throw UnsupportedOperationException("Changing permissions is not supported on this filesystem")
    }

    fun parentOf(uri: VfsUri): VfsUri?
    fun resolve(parent: VfsUri, childName: String): VfsUri
    suspend fun listLight(uri: VfsUri): List<VfsNode> = list(uri)
    suspend fun diskUsage(uri: VfsUri): DiskUsage? = null
    fun searchFastPath(request: SearchRequest):
            Flow<SearchProgressState>? =
        null

    fun supportsSymlinks(uri: VfsUri): Boolean = false

    suspend fun readLink(uri: VfsUri): String? = null

    suspend fun createSymlink(parent: VfsUri, linkName: String, targetPath: String): VfsUri {
        throw UnsupportedOperationException("Symbolic links are not supported on this filesystem")
    }

    suspend fun canonicalLocation(uri: VfsUri, followFinalSymlink: Boolean = true): String =
        uri.toUriString().trimEnd('/')

    suspend fun calculateRemoteChecksum(
        uri: VfsUri,
        algorithm: ChecksumAlgorithm
    ): String? = null

    suspend fun copyDirect(
        source: VfsUri,
        targetParent: VfsUri,
        newName: String,
        recursive: Boolean = false
    ): Boolean = false
}

class VfsManager {
    private val providers = mutableMapOf<String, VfsProvider>()

    @Volatile
    var autoBackupPolicy: AutoBackupPolicy = AutoBackupPolicy()

    fun register(provider: VfsProvider) {
        providers[provider.scheme] = provider
    }

    fun providerFor(uri: VfsUri): VfsProvider {
        return providers[uri.scheme]
            ?: throw IllegalArgumentException("No VFS provider registered for scheme: ${uri.scheme}")
    }

    fun isWritable(uri: VfsUri): Boolean = providerFor(uri).isWritable(uri)

    suspend fun list(uri: VfsUri): List<VfsNode> = providerFor(uri).list(uri)

    suspend fun exists(uri: VfsUri): Boolean = providerFor(uri).exists(uri)

    suspend fun openInputStream(uri: VfsUri): InputStream = providerFor(uri).openInputStream(uri)

    suspend fun openOutputStream(uri: VfsUri): OutputStream {
        createBackupIfNeeded(uri)
        return providerFor(uri).openOutputStream(uri)
    }

    private suspend fun createBackupIfNeeded(uri: VfsUri) = withContext(Dispatchers.IO) {
        val policy = autoBackupPolicy
        if (!policy.enabled) return@withContext
        if (uri.scheme == VfsUri.SCHEME_REMOTE && !policy.includeRemote) return@withContext
        if (uri.scheme == VfsUri.SCHEME_ARCHIVE) return@withContext

        val provider = providerFor(uri)
        if (!provider.isWritable(uri)) return@withContext

        val parent = provider.parentOf(uri) ?: return@withContext
        val fileName = runCatching { provider.stat(uri)?.name }.getOrNull()
            ?: uri.displayPath().trimEnd('/').substringAfterLast('/')
        if (fileName.isBlank() || fileName.endsWith(".bak", ignoreCase = true)) return@withContext

        val exists = runCatching { provider.exists(uri) }.getOrDefault(false)
        if (!exists) return@withContext

        val backupName = "$fileName.bak"
        val backupUri = provider.resolve(parent, backupName)

        runCatching {
            if (!provider.copyDirect(uri, parent, backupName, recursive = false)) {
                provider.openInputStream(uri).use { input ->
                    provider.openOutputStream(backupUri).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                }
            }
        }
    }

    suspend fun createFile(parent: VfsUri, name: String): VfsUri =
        providerFor(parent).createFile(parent, name)

    suspend fun createDirectory(parent: VfsUri, name: String): VfsUri =
        providerFor(parent).createDirectory(parent, name)

    suspend fun delete(uri: VfsUri) = providerFor(uri).delete(uri)

    fun parentOf(uri: VfsUri): VfsUri? = providerFor(uri).parentOf(uri)

    fun resolve(parent: VfsUri, childName: String): VfsUri =
        providerFor(parent).resolve(parent, childName)

    suspend fun renameWithProgress(
        source: VfsNode,
        requestedName: String,
        conflictSession: ConflictSession,
        onProgress: (currentName: String, bytesDelta: Long) -> Unit
    ): VfsUri? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val trimmed = requestedName.trim()
        if (trimmed.isEmpty() ||
            trimmed == "." ||
            trimmed == ".." ||
            trimmed.contains('/') ||
            trimmed.contains('\\') ||
            trimmed.contains('\u0000')
        ) {
            throw IllegalArgumentException("Invalid file name: $requestedName")
        }
        if (trimmed == source.name) return@withContext source.uri

        val parentUri = parentOf(source.uri)
            ?: throw UnsupportedOperationException("Cannot rename root directory")
        val provider = providerFor(parentUri)
        if (!provider.isWritable(parentUri) || !provider.isWritable(source.uri)) {
            throw UnsupportedOperationException("Filesystem is read-only")
        }

        val isCaseOnlySelfRename = trimmed.equals(source.name, ignoreCase = true) &&
                runCatching { listLight(parentUri).none { it.name == trimmed } }.getOrDefault(false)

        if (isCaseOnlySelfRename) {
            val targetUri = provider.resolve(parentUri, trimmed)
            if (!provider.moveDirect(source.uri, parentUri, trimmed)) {
                val tempName = ".ffm_case_${System.nanoTime()}"
                if (provider.moveDirect(source.uri, parentUri, tempName)) {
                    val tempUri = provider.resolve(parentUri, tempName)
                    if (!provider.moveDirect(tempUri, parentUri, trimmed)) {
                        provider.moveDirect(tempUri, parentUri, source.name)
                        throw java.io.IOException("Failed to rename: ${source.name}")
                    }
                } else {
                    throw java.io.IOException("Failed to rename: ${source.name}")
                }
            }
            onProgress(trimmed, source.size.coerceAtLeast(1L))
            return@withContext targetUri
        }

        val resolvedName = resolveTargetName(
            source = source,
            targetDir = parentUri,
            conflictSession = conflictSession,
            initialName = trimmed
        ) ?: return@withContext null

        val targetUri = provider.resolve(parentUri, resolvedName)
        if (targetUri == source.uri) return@withContext source.uri

        val sourceIsRealDir = source.isDirectory && !source.isSymlink
        val targetExists = assertCompatibleOverwrite(sourceIsRealDir, targetUri, resolvedName)

        if (!sourceIsRealDir) {
            if (targetExists) {
                provider.delete(targetUri)
            }
            if (provider.moveDirect(source.uri, parentUri, resolvedName)) {
                onProgress(resolvedName, source.size.coerceAtLeast(1L))
                return@withContext targetUri
            }
        } else if (!targetExists && provider.moveDirect(source.uri, parentUri, resolvedName)) {
            onProgress(resolvedName, source.size.coerceAtLeast(1L))
            return@withContext targetUri
        }

        if (source.isSymlink) {
            copySymlink(source, parentUri, provider, resolvedName, onProgress)
            delete(source.uri)
            return@withContext targetUri
        }

        if (source.isDirectory) {
            val destDir = if (targetExists) targetUri else provider.createDirectory(parentUri, resolvedName)
            val children = list(source.uri).filterNot { it.isParentEntry }
            for (child in children) {
                moveWithProgress(child, destDir, conflictSession, onProgress)
            }
            if (list(source.uri).none { !it.isParentEntry }) {
                delete(source.uri)
            }
        } else {
            val buffer = ByteArray(64 * 1024)
            openInputStream(source.uri).use { input ->
                provider.openOutputStream(targetUri).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        onProgress(resolvedName, read.toLong())
                    }
                }
            }
            delete(source.uri)
        }
        targetUri
    }

    suspend fun calculateTotalBytes(nodes: List<VfsNode>): Long = withContext(Dispatchers.IO) {
        var total = 0L
        for (node in nodes) {
            currentCoroutineContext().ensureActive()
            if (node.isSymlink) {
                total += 1L
            } else if (node.isDirectory) {
                val children = list(node.uri).filterNot { it.isParentEntry }
                total += calculateTotalBytes(children)
            } else {
                total += node.size.coerceAtLeast(0L)
            }
        }
        total
    }

    fun supportsChmod(uri: VfsUri): Boolean = providerFor(uri).supportsChmod(uri)

    suspend fun stat(uri: VfsUri): VfsNode? = providerFor(uri).stat(uri)

    suspend fun chmod(uri: VfsUri, mode: Int, recursive: Boolean) =
        providerFor(uri).chmod(uri, mode, recursive)

    suspend fun generateAutoRenameName(
        parent: VfsUri,
        originalName: String,
        isDirectory: Boolean
    ): String {
        val (rawStem, ext) = if (!isDirectory) {
            val dot = originalName.lastIndexOf('.')
            if (dot > 0) {
                originalName.substring(0, dot) to originalName.substring(dot)
            } else {
                originalName to ""
            }
        } else {
            originalName to ""
        }

        val match = AUTO_RENAME_SUFFIX_REGEX.matchEntire(rawStem)
        val parsedIndex = match?.groupValues?.get(2)?.toIntOrNull()
        val (baseStem, startIndex) = if (match != null && parsedIndex != null) {
            match.groupValues[1] to (parsedIndex + 1)
        } else {
            rawStem to 1
        }

        var index = startIndex
        while (true) {
            val candidate = "$baseStem ($index)$ext"
            if (!exists(resolve(parent, candidate))) {
                return candidate
            }
            index++
        }
    }

    suspend fun areFilesIdentical(a: VfsNode, b: VfsNode): Boolean = withContext(Dispatchers.IO) {
        if (a.isSymlink || b.isSymlink) {
            if (!a.isSymlink || !b.isSymlink) return@withContext false
            val targetA = a.symlinkTarget ?: readLink(a.uri)
            val targetB = b.symlinkTarget ?: readLink(b.uri)
            return@withContext targetA != null && targetA == targetB
        }
        if (a.isDirectory || b.isDirectory) return@withContext false
        if (canonicalLocation(a.uri, followFinalSymlink = false) ==
            canonicalLocation(b.uri, followFinalSymlink = false)
        ) return@withContext true
        if (a.size != b.size) return@withContext false

        val bufA = ByteArray(64 * 1024)
        val bufB = ByteArray(64 * 1024)
        openInputStream(a.uri).use { inA ->
            openInputStream(b.uri).use { inB ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val readA = readFully(inA, bufA)
                    val readB = readFully(inB, bufB)
                    if (readA != readB) return@withContext false
                    if (readA == 0) break
                    for (i in 0 until readA) {
                        if (bufA[i] != bufB[i]) return@withContext false
                    }
                }
            }
        }
        true
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read == -1) break
            offset += read
        }
        return offset
    }

    suspend fun copyWithProgress(
        source: VfsNode,
        targetDir: VfsUri,
        conflictSession: ConflictSession,
        onProgress: (currentName: String, bytesDelta: Long) -> Unit
    ): Unit = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val targetProvider = providerFor(targetDir)
        if (!targetProvider.isWritable(targetDir)) {
            throw UnsupportedOperationException("Target filesystem is read-only")
        }

        val resolvedName =
            resolveTargetName(source, targetDir, conflictSession) ?: return@withContext
        val targetUri = targetProvider.resolve(targetDir, resolvedName)

        val sourceKey = canonicalLocation(source.uri, followFinalSymlink = !source.isSymlink)
        val targetKey = canonicalLocation(targetUri, followFinalSymlink = false)
        if (sourceKey == targetKey) {
            onProgress(resolvedName, source.size.coerceAtLeast(0L))
            return@withContext
        }

        if (source.isSymlink) {
            copySymlink(source, targetDir, targetProvider, resolvedName, onProgress)
            return@withContext
        }

        val sourceIsRealDir = source.isDirectory && !source.isSymlink
        val targetExists = assertCompatibleOverwrite(sourceIsRealDir, targetUri, resolvedName)
        if (source.uri.scheme == targetDir.scheme) {
            val targetDirKey = canonicalLocation(targetDir, followFinalSymlink = true)
            val isDescendantCopy = source.isDirectory && isSameOrDescendant(sourceKey, targetDirKey)
            val canServerCopy = !isDescendantCopy && (!source.isDirectory || !targetExists)
            if (canServerCopy &&
                targetProvider.copyDirect(source.uri, targetDir, resolvedName, source.isDirectory)
            ) {
                onProgress(resolvedName, source.size.coerceAtLeast(1L))
                return@withContext
            }
        }

        if (source.isDirectory) {
            // Snapshot the source tree before creating destDir so copying into a
            // descendant can never observe newly created entries.
            val childrenSnapshot = snapshotChildren(source.uri)
            val destDir = if (targetExists) targetUri else targetProvider.createDirectory(targetDir, resolvedName)
            for (child in childrenSnapshot) {
                executeCopyPlan(child, destDir, conflictSession, onProgress)
            }
        } else {
            streamCopyFile(source.uri, targetProvider, targetUri, resolvedName, onProgress)
        }
    }

    private suspend fun assertCompatibleOverwrite(
        sourceIsRealDir: Boolean,
        targetUri: VfsUri,
        resolvedName: String
    ): Boolean {
        val existing = stat(targetUri) ?: return false
        val targetIsRealDir = existing.isDirectory && !existing.isSymlink
        if (sourceIsRealDir != targetIsRealDir) {
            throw java.io.IOException(
                if (targetIsRealDir) {
                    "Cannot overwrite directory with file: $resolvedName"
                } else {
                    "Cannot overwrite file with directory: $resolvedName"
                }
            )
        }
        return true
    }

    private suspend fun executeCopyPlan(
        plan: CopyPlanNode,
        targetDir: VfsUri,
        conflictSession: ConflictSession,
        onProgress: (currentName: String, bytesDelta: Long) -> Unit
    ) {
        currentCoroutineContext().ensureActive()
        val source = plan.node
        val targetProvider = providerFor(targetDir)
        val resolvedName =
            resolveTargetName(source, targetDir, conflictSession) ?: return
        val targetUri = targetProvider.resolve(targetDir, resolvedName)

        val sourceKey = canonicalLocation(source.uri, followFinalSymlink = !source.isSymlink)
        val targetKey = canonicalLocation(targetUri, followFinalSymlink = false)
        if (sourceKey == targetKey) {
            onProgress(resolvedName, source.size.coerceAtLeast(0L))
            return
        }

        val sourceIsRealDir = source.isDirectory && !source.isSymlink
        val targetExists = assertCompatibleOverwrite(sourceIsRealDir, targetUri, resolvedName)

        if (source.isSymlink) {
            copySymlink(source, targetDir, targetProvider, resolvedName, onProgress)
            return
        }

        when (plan) {
            is CopyPlanNode.Directory -> {
                val destDir = if (targetExists) {
                    targetUri
                } else {
                    targetProvider.createDirectory(targetDir, resolvedName)
                }
                for (child in plan.children) {
                    executeCopyPlan(child, destDir, conflictSession, onProgress)
                }
            }

            is CopyPlanNode.Leaf -> {
                if (source.uri.scheme == targetDir.scheme &&
                    targetProvider.copyDirect(source.uri, targetDir, resolvedName, recursive = false)
                ) {
                    onProgress(resolvedName, source.size.coerceAtLeast(1L))
                    return
                }
                streamCopyFile(source.uri, targetProvider, targetUri, resolvedName, onProgress)
            }
        }
    }

    suspend fun moveWithProgress(
        source: VfsNode,
        targetDir: VfsUri,
        conflictSession: ConflictSession,
        onProgress: (currentName: String, bytesDelta: Long) -> Unit
    ): Unit = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val sourceProvider = providerFor(source.uri)
        val targetProvider = providerFor(targetDir)
        if (!targetProvider.isWritable(targetDir) || !sourceProvider.isWritable(source.uri)) {
            throw UnsupportedOperationException("Filesystem is read-only")
        }

        val sourceKey = canonicalLocation(source.uri, followFinalSymlink = !source.isSymlink)
        val targetDirKey = canonicalLocation(targetDir, followFinalSymlink = true)
        if (source.isDirectory && !source.isSymlink && isSameOrDescendant(sourceKey, targetDirKey)) {
            throw java.io.IOException("Cannot move a directory into itself: ${source.name}")
        }

        val initialTargetUri = targetProvider.resolve(targetDir, source.name)
        if (sourceKey == canonicalLocation(initialTargetUri, followFinalSymlink = false)) {
            onProgress(source.name, source.size.coerceAtLeast(0L))
            return@withContext
        }

        val resolvedName =
            resolveTargetName(source, targetDir, conflictSession) ?: return@withContext
        val targetUri = targetProvider.resolve(targetDir, resolvedName)
        if (sourceKey == canonicalLocation(targetUri, followFinalSymlink = false)) {
            onProgress(resolvedName, source.size.coerceAtLeast(0L))
            return@withContext
        }

        val sourceIsRealDir = source.isDirectory && !source.isSymlink
        val targetExists = assertCompatibleOverwrite(sourceIsRealDir, targetUri, resolvedName)

        if (source.uri.scheme == targetDir.scheme && !(sourceIsRealDir && targetExists)) {
            if (targetExists) {
                targetProvider.delete(targetUri)
            }
            if (sourceProvider.moveDirect(source.uri, targetDir, resolvedName)) {
                onProgress(resolvedName, source.size.coerceAtLeast(1L))
                return@withContext
            }
        }

        if (source.isSymlink) {
            copySymlink(source, targetDir, targetProvider, resolvedName, onProgress)
            delete(source.uri)
            return@withContext
        }

        if (source.isDirectory) {
            val destDir = if (targetExists) targetUri else targetProvider.createDirectory(targetDir, resolvedName)
            val children = list(source.uri).filterNot { it.isParentEntry }
            for (child in children) {
                moveWithProgress(child, destDir, conflictSession, onProgress)
            }
            if (list(source.uri).none { !it.isParentEntry }) {
                delete(source.uri)
            }
        } else {
            streamCopyFile(source.uri, targetProvider, targetUri, resolvedName, onProgress)
            delete(source.uri)
        }
    }

    private suspend fun copySymlink(
        source: VfsNode,
        targetDir: VfsUri,
        targetProvider: VfsProvider,
        resolvedName: String,
        onProgress: (currentName: String, bytesDelta: Long) -> Unit
    ) {
        val targetUri = targetProvider.resolve(targetDir, resolvedName)
        if (canonicalLocation(source.uri, followFinalSymlink = false) ==
            canonicalLocation(targetUri, followFinalSymlink = false)
        ) {
            onProgress(resolvedName, 1L)
            return
        }
        val linkTarget = source.symlinkTarget ?: readLink(source.uri)
        if (linkTarget != null && targetProvider.supportsSymlinks(targetDir)) {
            if (targetProvider.exists(targetUri)) {
                targetProvider.delete(targetUri)
            }
            try {
                targetProvider.createSymlink(targetDir, resolvedName, linkTarget)
                onProgress(resolvedName, 1L)
                return
            } catch (e: java.io.IOException) {
                if (source.isBrokenSymlink || source.isDirectory) {
                    throw e
                }
            }
        }
        if (source.isBrokenSymlink) {
            throw java.io.IOException("Cannot copy broken symlink to this filesystem: ${source.name}")
        }
        if (source.isDirectory) {
            throw java.io.IOException("Cannot copy directory symlink to a filesystem that does not support symlinks: ${source.name}")
        }
        val buffer = ByteArray(64 * 1024)
        openInputStream(source.uri).use { input ->
            targetProvider.openOutputStream(targetUri).use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    onProgress(resolvedName, read.toLong())
                }
            }
        }
    }

    private suspend fun resolveTargetName(
        source: VfsNode,
        targetDir: VfsUri,
        conflictSession: ConflictSession,
        initialName: String = source.name
    ): String? {
        var candidateName = initialName
        while (true) {
            val candidateUri = resolve(targetDir, candidateName)
            if (!exists(candidateUri)) return candidateName

            val existingNode = stat(candidateUri) ?: VfsNode(
                uri = candidateUri,
                name = candidateName,
                isDirectory = source.isDirectory
            )
            val suggested = generateAutoRenameName(targetDir, candidateName, source.isDirectory)
            when (
                val resolved = conflictSession.resolve(
                    source = source,
                    destination = existingNode,
                    suggestedAutoRename = suggested,
                    isIdentical = { areFilesIdentical(source, existingNode) }
                )
            ) {
                ResolvedConflict.Skip -> return null
                ResolvedConflict.Overwrite -> return candidateName
                is ResolvedConflict.Rename -> {
                    candidateName = resolved.newName
                }
            }
        }
    }

    fun supportsSymlinks(uri: VfsUri): Boolean = providerFor(uri).supportsSymlinks(uri)

    suspend fun readLink(uri: VfsUri): String? = providerFor(uri).readLink(uri)

    suspend fun createSymlink(parent: VfsUri, linkName: String, targetPath: String): VfsUri =
        providerFor(parent).createSymlink(parent, linkName, targetPath)

    suspend fun resolveSymlinkTarget(node: VfsNode): VfsUri? {
        val rawTarget = node.symlinkTarget ?: readLink(node.uri) ?: return null
        return when (node.uri.scheme) {
            VfsUri.SCHEME_LOCAL -> {
                val combined = if (rawTarget.startsWith("/")) {
                    rawTarget
                } else {
                    val parentPath = java.io.File(node.uri.path).parent ?: "/"
                    if (parentPath == "/") "/$rawTarget" else "$parentPath/$rawTarget"
                }
                VfsUri.local(normalizePosixPath(combined))
            }

            VfsUri.SCHEME_REMOTE -> {
                val slash = node.uri.path.indexOf('/')
                val configId = if (slash >= 0) node.uri.path.substring(0, slash) else node.uri.path
                val currentRel = if (slash >= 0) node.uri.path.substring(slash + 1).trim('/') else ""
                val combined = if (rawTarget.startsWith("/")) {
                    rawTarget
                } else {
                    val parentRel = if ('/' in currentRel) currentRel.substringBeforeLast('/') else ""
                    if (parentRel.isEmpty()) "/$rawTarget" else "/$parentRel/$rawTarget"
                }
                val normalizedRel = normalizePosixPath(combined).trim('/')
                VfsUri.remote(configId, normalizedRel)
            }

            else -> null
        }
    }

    suspend fun canonicalLocation(uri: VfsUri, followFinalSymlink: Boolean = true): String =
        providerFor(uri).canonicalLocation(uri, followFinalSymlink)

    private fun isSameOrDescendant(ancestorKey: String, candidateKey: String): Boolean {
        if (ancestorKey == candidateKey) return true
        val prefix = if (ancestorKey.endsWith("/")) ancestorKey else "$ancestorKey/"
        return candidateKey.startsWith(prefix)
    }

    private sealed interface CopyPlanNode {
        val node: VfsNode

        data class Leaf(override val node: VfsNode) : CopyPlanNode
        data class Directory(
            override val node: VfsNode,
            val children: List<CopyPlanNode>
        ) : CopyPlanNode
    }

    private suspend fun snapshotTree(node: VfsNode): CopyPlanNode {
        currentCoroutineContext().ensureActive()
        if (!node.isDirectory || node.isSymlink) {
            return CopyPlanNode.Leaf(node)
        }
        val children = list(node.uri)
            .filterNot { it.isParentEntry }
            .map { snapshotTree(it) }
        return CopyPlanNode.Directory(node, children)
    }

    private suspend fun snapshotChildren(dirUri: VfsUri): List<CopyPlanNode> {
        currentCoroutineContext().ensureActive()
        return list(dirUri)
            .filterNot { it.isParentEntry }
            .map { snapshotTree(it) }
    }

    private suspend fun streamCopyFile(
        sourceUri: VfsUri,
        targetProvider: VfsProvider,
        targetUri: VfsUri,
        displayName: String,
        onProgress: (currentName: String, bytesDelta: Long) -> Unit
    ) {
        val buffer = ByteArray(64 * 1024)
        openInputStream(sourceUri).use { input ->
            targetProvider.openOutputStream(targetUri).use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    onProgress(displayName, read.toLong())
                }
            }
        }
    }

    private fun normalizePosixPath(path: String): String {
        val stack = ArrayDeque<String>()
        for (segment in path.split('/')) {
            when {
                segment.isEmpty() || segment == "." -> Unit
                segment == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(segment)
            }
        }
        return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
    }

    suspend fun listLight(uri: VfsUri): List<VfsNode> = providerFor(uri).listLight(uri)
    suspend fun diskUsage(uri: VfsUri): DiskUsage? = providerFor(uri).diskUsage(uri)

    fun searchFastPath(request: SearchRequest): Flow<SearchProgressState>? =
        providerFor(request.rootUri).searchFastPath(request)

    fun parseRelativeSegments(rawInput: String): List<String>? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("/") || trimmed.contains('\\') || trimmed.contains('\u0000')) {
            return null
        }
        val withoutTrailing = trimmed.trimEnd('/')
        if (withoutTrailing.isEmpty()) return null
        val segments = withoutTrailing.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return null
        }
        return segments
    }

    suspend fun validateCreatePath(parent: VfsUri, rawInput: String): CreatePathCheck {
        if (rawInput.trim().isEmpty()) return CreatePathCheck.Empty
        val segments = parseRelativeSegments(rawInput) ?: return CreatePathCheck.InvalidPath

        var current = parent
        for (i in 0 until segments.lastIndex) {
            val seg = segments[i]
            val next = resolve(current, seg)
            val existing = stat(next)
            if (existing != null) {
                if (!existing.isDirectory) {
                    return CreatePathCheck.IntermediateIsFile(seg)
                }
            } else {
                return CreatePathCheck.Available
            }
            current = next
        }

        val targetUri = resolve(current, segments.last())
        val existingTarget = stat(targetUri) ?: return CreatePathCheck.Available
        return if (existingTarget.isDirectory) {
            CreatePathCheck.TargetDirectoryExists
        } else {
            CreatePathCheck.TargetFileExists
        }
    }

    suspend fun createNestedEntry(
        parent: VfsUri,
        rawInput: String,
        isDirectory: Boolean
    ): CreateEntryResult = withContext(Dispatchers.IO) {
        if (!isWritable(parent)) {
            throw UnsupportedOperationException("Target filesystem is read-only")
        }
        val trimmed = rawInput.trim()
        if (!isDirectory && trimmed.endsWith("/")) {
            throw IllegalArgumentException("Invalid file path: $rawInput")
        }
        val segments = parseRelativeSegments(trimmed)
            ?: throw IllegalArgumentException("Invalid path: $rawInput")

        val topLevelUri = resolve(parent, segments.first())
        var current = parent

        for (i in 0 until segments.lastIndex) {
            val seg = segments[i]
            val next = resolve(current, seg)
            val existing = stat(next)
            if (existing != null) {
                if (!existing.isDirectory) {
                    throw java.io.IOException("Cannot create directory over existing file: $seg")
                }
            } else {
                createDirectory(current, seg)
            }
            current = next
        }

        val leafName = segments.last()
        val targetUri = resolve(current, leafName)
        val existingTarget = stat(targetUri)

        if (isDirectory) {
            if (existingTarget != null) {
                if (existingTarget.isDirectory) {
                    return@withContext CreateEntryResult(
                        targetUri = targetUri,
                        topLevelUri = topLevelUri,
                        alreadyExisted = true
                    )
                }
                throw java.io.IOException("File already exists: $leafName")
            }
            val created = createDirectory(current, leafName)
            CreateEntryResult(
                targetUri = created,
                topLevelUri = topLevelUri,
                alreadyExisted = false
            )
        } else {
            if (existingTarget != null) {
                throw java.io.IOException("File already exists: $leafName")
            }
            val created = createFile(current, leafName)
            CreateEntryResult(
                targetUri = created,
                topLevelUri = topLevelUri,
                alreadyExisted = false
            )
        }
    }

    suspend fun calculateRemoteChecksum(
        uri: VfsUri,
        algorithm: ChecksumAlgorithm
    ): String? = providerFor(uri).calculateRemoteChecksum(uri, algorithm)

    private companion object {
        val AUTO_RENAME_SUFFIX_REGEX = Regex("""^(.+) \((\d+)\)$""")
    }
}