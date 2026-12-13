package dev.cubewhy.freefilemanager.vfs.remote

import dev.cubewhy.freefilemanager.search.SearchHit
import dev.cubewhy.freefilemanager.search.SearchProgressState
import dev.cubewhy.freefilemanager.search.SearchRequest
import dev.cubewhy.freefilemanager.vfs.DiskUsage
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsProvider
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class RemoteVfsProvider(
    private val store: RemoteStorageStore,
    private val registry: RemoteProtocolRegistry,
    private val cacheDir: File
) : VfsProvider {

    @Volatile
    var remoteSearchEnabled: Boolean = true

    override val scheme: String = VfsUri.SCHEME_REMOTE

    private val clients = ConcurrentHashMap<String, RemoteClient>()

    private data class ParsedRemoteUri(
        val configId: String,
        val relativePath: String
    )

    private fun parse(uri: VfsUri): ParsedRemoteUri {
        val slash = uri.path.indexOf('/')
        val configId = if (slash >= 0) uri.path.substring(0, slash) else uri.path
        val rel = if (slash >= 0) uri.path.substring(slash + 1).trim('/') else ""
        return ParsedRemoteUri(configId, rel)
    }

    private fun configFor(configId: String): RemoteStorageConfig {
        return store.getById(configId)
            ?: throw IOException("Remote storage configuration not found")
    }

    private fun clientFor(configId: String): RemoteClient {
        return clients.computeIfAbsent(configId) {
            createClient(configFor(configId))
        }
    }

    fun createClient(config: RemoteStorageConfig): RemoteClient {
        val descriptor = registry.requireById(config.protocolId)
        return descriptor.createClientErased(config, cacheDir)
    }

    suspend fun testConnection(config: RemoteStorageConfig) {
        createClient(config).use { client ->
            client.testConnection()
        }
    }

    fun invalidateClient(configId: String) {
        clients.remove(configId)?.let { runCatching { it.close() } }
    }

    fun closeAll() {
        val snapshot = clients.values.toList()
        clients.clear()
        snapshot.forEach { runCatching { it.close() } }
    }

    override fun isWritable(uri: VfsUri): Boolean = true

    override fun supportsChmod(uri: VfsUri): Boolean {
        val config = RemoteStorageStore.cachedConfig(parse(uri).configId) ?: return false
        return registry.findById(config.protocolId)?.supportsChmod == true
    }

    override fun supportsSymlinks(uri: VfsUri): Boolean {
        val config = RemoteStorageStore.cachedConfig(parse(uri).configId) ?: return false
        return registry.findById(config.protocolId)?.supportsSymlinks == true
    }

    override suspend fun list(uri: VfsUri): List<VfsNode> {
        val parsed = parse(uri)
        val entries = clientFor(parsed.configId).list(parsed.relativePath)
        return entries.map { entry ->
            val childRel = if (parsed.relativePath.isEmpty()) {
                entry.name
            } else {
                "${parsed.relativePath}/${entry.name}"
            }
            entry.toVfsNode(VfsUri.remote(parsed.configId, childRel))
        }
    }

    override suspend fun stat(uri: VfsUri): VfsNode? {
        val parsed = parse(uri)
        return clientFor(parsed.configId).stat(parsed.relativePath)?.toVfsNode(uri)
    }

    override suspend fun exists(uri: VfsUri): Boolean {
        val parsed = parse(uri)
        return clientFor(parsed.configId).exists(parsed.relativePath)
    }

    override suspend fun openInputStream(uri: VfsUri): InputStream {
        val parsed = parse(uri)
        return clientFor(parsed.configId).openInputStream(parsed.relativePath)
    }

    override suspend fun openOutputStream(uri: VfsUri): OutputStream {
        val parsed = parse(uri)
        return clientFor(parsed.configId).openOutputStream(parsed.relativePath)
    }

    override suspend fun createFile(parent: VfsUri, name: String): VfsUri {
        val target = resolve(parent, name)
        val parsed = parse(target)
        clientFor(parsed.configId).createFile(parsed.relativePath)
        return target
    }

    override suspend fun createDirectory(parent: VfsUri, name: String): VfsUri {
        val target = resolve(parent, name)
        val parsed = parse(target)
        clientFor(parsed.configId).createDirectory(parsed.relativePath)
        return target
    }

    override suspend fun delete(uri: VfsUri) {
        val parsed = parse(uri)
        clientFor(parsed.configId).delete(parsed.relativePath)
    }

    override suspend fun moveDirect(source: VfsUri, targetParent: VfsUri, newName: String): Boolean {
        val src = parse(source)
        val dstParent = parse(targetParent)
        if (src.configId != dstParent.configId) return false
        val dstRel = if (dstParent.relativePath.isEmpty()) {
            newName
        } else {
            "${dstParent.relativePath}/$newName"
        }
        return clientFor(src.configId).rename(src.relativePath, dstRel)
    }

    override suspend fun copyDirect(
        source: VfsUri,
        targetParent: VfsUri,
        newName: String,
        recursive: Boolean
    ): Boolean {
        val src = parse(source)
        val dstParent = parse(targetParent)
        if (src.configId != dstParent.configId) return false
        val dstRel = if (dstParent.relativePath.isEmpty()) {
            newName
        } else {
            "${dstParent.relativePath}/$newName"
        }
        return clientFor(src.configId).copyServerSide(src.relativePath, dstRel, recursive)
    }

    override suspend fun chmod(uri: VfsUri, mode: Int, recursive: Boolean) {
        val parsed = parse(uri)
        clientFor(parsed.configId).chmod(parsed.relativePath, mode, recursive)
    }

    override suspend fun readLink(uri: VfsUri): String? {
        val parsed = parse(uri)
        return clientFor(parsed.configId).readLink(parsed.relativePath)
    }

    override suspend fun createSymlink(parent: VfsUri, linkName: String, targetPath: String): VfsUri {
        val target = resolve(parent, linkName)
        val parsed = parse(target)
        clientFor(parsed.configId).createSymlink(parsed.relativePath, targetPath)
        return target
    }

    override suspend fun diskUsage(uri: VfsUri): DiskUsage? {
        val parsed = parse(uri)
        return clientFor(parsed.configId).diskUsage(parsed.relativePath)
    }

    override fun parentOf(uri: VfsUri): VfsUri? {
        val parsed = parse(uri)
        if (parsed.relativePath.isEmpty()) return null
        val slash = parsed.relativePath.lastIndexOf('/')
        val parentRel = if (slash >= 0) parsed.relativePath.substring(0, slash) else ""
        return VfsUri.remote(parsed.configId, parentRel)
    }

    override fun resolve(parent: VfsUri, childName: String): VfsUri {
        val parsed = parse(parent)
        val childRel = if (parsed.relativePath.isEmpty()) {
            childName
        } else {
            "${parsed.relativePath}/$childName"
        }
        return VfsUri.remote(parsed.configId, childRel)
    }

    override suspend fun calculateRemoteChecksum(
        uri: VfsUri,
        algorithm: dev.cubewhy.freefilemanager.util.ChecksumAlgorithm
    ): String? {
        val parsed = parse(uri)
        return clientFor(parsed.configId).calculateChecksum(parsed.relativePath, algorithm)
    }

    override fun searchFastPath(
        request: SearchRequest
    ): kotlinx.coroutines.flow.Flow<SearchProgressState>? {
        if (!remoteSearchEnabled) return null
        val parsed = parse(request.rootUri)
        val client = runCatching { clientFor(parsed.configId) }.getOrNull() ?: return null
        if (!client.supportsRemoteSearch()) return null

        return kotlinx.coroutines.flow.channelFlow {
            val startTime = System.currentTimeMillis()
            val hits = Collections.synchronizedList(
                ArrayList<SearchHit>()
            )
            val scanned = AtomicInteger(0)
            val done = AtomicBoolean(false)

            val emitterJob = launch {
                while (!done.get()) {
                    delay(60L.milliseconds)
                    val snapshot = synchronized(hits) { hits.toList() }
                    send(
                        SearchProgressState(
                            isRunning = true,
                            scannedCount = scanned.get(),
                            hits = snapshot,
                            elapsedMs = System.currentTimeMillis() - startTime
                        )
                    )
                }
            }

            val succeeded = try {
                client.searchRemote(parsed.relativePath, request) { match ->
                    scanned.incrementAndGet()
                    val fullRel = if (parsed.relativePath.isEmpty()) {
                        match.relativePath
                    } else {
                        "${parsed.relativePath}/${match.relativePath}"
                    }
                    val nodeUri = VfsUri.remote(parsed.configId, fullRel)
                    val name = match.relativePath.substringAfterLast('/')
                    val node = VfsNode(
                        uri = nodeUri,
                        name = name,
                        isDirectory = match.isDirectory
                    )
                    hits.add(
                        SearchHit(
                            node = node,
                            relativePath = match.relativePath,
                            matchLineNumber = match.matchLineNumber,
                            matchPreview = match.matchPreview
                        )
                    )
                }
            } finally {
                done.set(true)
                emitterJob.cancel()
            }

            if (!succeeded) {
                throw UnsupportedOperationException("Remote search unavailable, falling back to VFS traversal")
            }

            val finalHits = synchronized(hits) { hits.toList() }
            send(
                SearchProgressState(
                    isRunning = false,
                    scannedCount = scanned.get(),
                    hits = finalHits,
                    elapsedMs = System.currentTimeMillis() - startTime
                )
            )
        }.flowOn(Dispatchers.IO)
    }

    private fun RemoteEntry.toVfsNode(uri: VfsUri): VfsNode = VfsNode(
        uri = uri,
        name = name,
        isDirectory = isDirectory,
        size = size,
        lastModified = lastModified,
        mode = mode,
        owner = owner,
        symlinkTarget = symlinkTarget,
        isBrokenSymlink = isBrokenSymlink
    )

    companion object {
        fun formatDisplayPath(uri: VfsUri): String {
            val slash = uri.path.indexOf('/')
            val configId = if (slash >= 0) uri.path.substring(0, slash) else uri.path
            val rel = if (slash >= 0) uri.path.substring(slash + 1).trim('/') else ""
            val config = RemoteStorageStore.cachedConfig(configId)
            val label = config?.displayName ?: "Remote"
            return if (rel.isEmpty()) "$label:/" else "$label:/$rel"
        }

        fun tryResolveDisplayPath(input: String, currentUri: VfsUri): VfsUri? {
            val sep = input.indexOf(":/")
            if (sep > 0) {
                val label = input.substring(0, sep)
                val rel = input.substring(sep + 2).trim('/')
                val matched = RemoteStorageStore.allCachedConfigs()
                    .firstOrNull { it.displayName == label }
                if (matched != null) {
                    return VfsUri.remote(matched.id, rel)
                }
            }
            if (currentUri.scheme == VfsUri.SCHEME_REMOTE && input.startsWith("/")) {
                val configId = currentUri.path.substringBefore('/')
                return VfsUri.remote(configId, input.trim('/'))
            }
            return null
        }
    }
}